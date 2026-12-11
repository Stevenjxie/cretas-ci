package com.cretas.aims.service.execution;

import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.intent.MultiIntentResult;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import com.cretas.aims.util.RetiredAnalysisContext;

/**
 * 多意图执行服务
 *
 * 负责复合意图识别、子请求拆分、并行 / 串行执行、
 * 结果合并、用户确认流程。
 */
@Slf4j
@Service
public class MultiIntentExecutionService {

    private final AIIntentService aiIntentService;
    private final IntentExecutionOrchestrator orchestrator;
    private final SseStreamingService sseStreamingService;
    private final IntentConfigManagementService intentConfigManagementService;

    @Value("${cretas.ai.multi-intent.enabled:true}")
    private boolean multiIntentEnabled;

    /**
     * 不是多意图时回退的单意图一轮 = 与 /execute 同一条流式管线 (意图蒸馏③ PR-3; 原先回退到编排器的识别分支, 已删)。
     * null 只在裸构造的单测里出现。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @Lazy
    private StreamTurnCollector streamTurnCollector;

    private IntentExecuteResponse singleTurn(String factoryId, IntentExecuteRequest request, Long userId, String userRole) {
        if (streamTurnCollector != null && streamTurnCollector.route(request).viaStream()) {
            return streamTurnCollector.collect(factoryId, request, userId, userRole);
        }
        return orchestrator.execute(factoryId, request, userId, userRole);
    }

    public MultiIntentExecutionService(@Lazy AIIntentService aiIntentService,
                                       @Lazy IntentExecutionOrchestrator orchestrator,
                                       SseStreamingService sseStreamingService,
                                       IntentConfigManagementService intentConfigManagementService) {
        this.aiIntentService = aiIntentService;
        this.orchestrator = orchestrator;
        this.sseStreamingService = sseStreamingService;
        this.intentConfigManagementService = intentConfigManagementService;
    }

    private void requireFactoryIntentAccess(String factoryId, String userRole) {
        if (RetiredAnalysisContext.isRetiredIdentity(factoryId, userRole)) {
            RetiredAnalysisContext.requireFactory(factoryId, "RESTAURANT", userRole);
        }
        final String domain;
        try {
            domain = intentConfigManagementService.resolveBusinessDomain(factoryId);
        } catch (RuntimeException e) {
            throw new com.cretas.aims.exception.BusinessException(503,
                    "无法确认租户业务类型，暂不可执行意图")
                    .withCode("TENANT_TYPE_UNAVAILABLE");
        }
        RetiredAnalysisContext.requireFactory(factoryId, domain, userRole);
    }

    // ==================== 公开方法 ====================

    /**
     * 执行多意图请求（公共方法）
     */
    public IntentExecuteResponse executeMultiIntent(String factoryId, IntentExecuteRequest request,
                                                     Long userId, String userRole) {
        requireFactoryIntentAccess(factoryId, userRole);
        if (com.cretas.aims.ai.tool.PersonalPayRefusalGuard.refuses(request.getUserInput())) {
            return IntentExecutionOrchestrator.personalPayRefusalResponse();
        }
        if (com.cretas.aims.ai.tool.OwnFactoryDataOnlyGuard.refusesBeforeRouting(request.getUserInput())) {
            return IntentExecutionOrchestrator.externalDataRefusalResponse("multi", factoryId);
        }
        AuthenticatedActor trustedActor = AuthenticatedActor.fromCurrentExecution().orElse(null);
        log.info("执行多意图识别: factoryId={}, userInput='{}'",
                factoryId,
                request.getUserInput() != null && request.getUserInput().length() > 50 ?
                        request.getUserInput().substring(0, 50) + "..." : request.getUserInput());

        if (!multiIntentEnabled) {
            log.info("多意图功能已禁用，回退到单意图执行");
            return singleTurn(factoryId, request, userId, userRole);
        }

        String userInput = request.getUserInput();
        if (userInput == null || userInput.trim().isEmpty()) {
            return IntentExecuteResponse.builder()
                    .intentRecognized(false)
                    .status("FAILED")
                    .message("用户输入不能为空")
                    .executedAt(LocalDateTime.now())
                    .build();
        }

        // 1. 调用多意图识别
        MultiIntentResult multiResult;
        try {
            multiResult = aiIntentService.recognizeMultiIntent(userInput, factoryId);
        } catch (Exception e) {
            log.error("多意图识别失败: factoryId={}, error={}", factoryId, e.getMessage(), e);
            return singleTurn(factoryId, request, userId, userRole);
        }

        // 2. 回退判断
        if (multiResult == null || !multiResult.isMultiIntent()
                || multiResult.getIntents() == null || multiResult.getIntents().isEmpty()) {
            log.info("非多意图请求，回退到单意图执行");
            return singleTurn(factoryId, request, userId, userRole);
        }

        log.info("识别到多意图: intentCount={}, strategy={}, confidence={}",
                multiResult.getIntents().size(),
                multiResult.getExecutionStrategy(),
                multiResult.getOverallConfidence());

        // 3. 检查是否需要用户确认
        if (multiResult.requiresUserConfirmation()) {
            log.info("多意图需要用户确认: strategy={}, confidence={}",
                    multiResult.getExecutionStrategy(), multiResult.getOverallConfidence());
            return buildMultiIntentUserConfirmationResponse(multiResult, factoryId);
        }

        // 4. 根据执行策略执行
        MultiIntentResult.ExecutionStrategy strategy = multiResult.getExecutionStrategy();
        List<IntentExecuteResponse> results;

        try {
            if (strategy == MultiIntentResult.ExecutionStrategy.PARALLEL) {
                results = executeMultiIntentParallel(multiResult, request, factoryId, userId, userRole, trustedActor);
            } else {
                results = executeMultiIntentSequential(multiResult, request, factoryId, userId, userRole, trustedActor);
            }
        } catch (Exception e) {
            log.error("多意图执行失败: strategy={}, error={}", strategy, e.getMessage(), e);
            return IntentExecuteResponse.builder()
                    .intentRecognized(true)
                    .status("FAILED")
                    .message("多意图执行失败: " + e.getMessage())
                    .multiIntentResult(true)
                    .executedAt(LocalDateTime.now())
                    .build();
        }

        // 5. 合并执行结果
        return mergeMultiIntentExecutionResults(results, multiResult);
    }

    /**
     * 从 IntentMatchResult 执行多意图（内部路径）
     */
    public IntentExecuteResponse executeMultiIntentFromMatchResult(IntentExecuteRequest request,
                                                                    IntentMatchResult intentResult,
                                                                    String factoryId,
                                                                    Long userId,
                                                                    String userRole) {
        requireFactoryIntentAccess(factoryId, userRole);
        if (request != null && com.cretas.aims.ai.tool.PersonalPayRefusalGuard.refuses(request.getUserInput())) {
            return IntentExecutionOrchestrator.personalPayRefusalResponse();
        }
        if (request != null && com.cretas.aims.ai.tool.OwnFactoryDataOnlyGuard.refusesBeforeRouting(request.getUserInput())) {
            return IntentExecutionOrchestrator.externalDataRefusalResponse("multi-match", factoryId);
        }
        List<IntentMatchResult.IntentMatch> intents = intentResult.getAdditionalIntents();
        AuthenticatedActor trustedActor = AuthenticatedActor.fromCurrentExecution().orElse(null);
        if (intents == null || intents.isEmpty()) {
            return executeSingleIntent(request, intentResult, factoryId, userId, userRole);
        }

        MultiIntentResult.ExecutionStrategy strategy = intentResult.getExecutionStrategy();
        if (strategy == MultiIntentResult.ExecutionStrategy.USER_CONFIRM
            || intentResult.getConfidence() < 0.7) {
            return buildMultiIntentConfirmationResponse(intentResult);
        }

        List<IntentExecuteResponse> results;

        if (strategy == MultiIntentResult.ExecutionStrategy.PARALLEL) {
            var tasks = intents.stream()
                    .map(intent -> RequestLocaleContext.captureSupplier(() -> executeSingleIntentByCode(
                            request, intent.getIntentCode(), intent.getExtractedParams(),
                            factoryId, userId, userRole, trustedActor)))
                    .toList();
            results = tasks.parallelStream().map(Supplier::get).toList();
        } else {
            results = new ArrayList<>();
            for (IntentMatchResult.IntentMatch intent : intents) {
                IntentExecuteResponse result = executeSingleIntentByCode(
                    request, intent.getIntentCode(), intent.getExtractedParams(),
                    factoryId, userId, userRole, trustedActor);
                results.add(result);
            }
        }

        return mergeMultiIntentResultsFromMatchResult(results, intentResult);
    }

    // ==================== 内部方法 ====================

    private IntentExecuteResponse executeSingleIntent(IntentExecuteRequest request,
                                                       IntentMatchResult intentResult,
                                                       String factoryId,
                                                       Long userId,
                                                       String userRole) {
        if (intentResult.getBestMatch() != null) {
            request.setIntentCode(intentResult.getBestMatch().getIntentCode());
            return orchestrator.executeWithExplicitIntent(factoryId, request, userId, userRole);
        }
        return IntentExecuteResponse.builder()
                .status("FAILED")
                .message("无法识别意图")
                .executedAt(LocalDateTime.now())
                .build();
    }

    private IntentExecuteResponse executeSingleIntentByCode(IntentExecuteRequest request,
                                                             String intentCode,
                                                             Map<String, Object> extractedParams,
                                                             String factoryId,
                                                             Long userId,
                                                             String userRole,
                                                             AuthenticatedActor trustedActor) {
        IntentExecuteRequest subRequest = IntentExecuteRequest.builder()
                .userInput(request.getUserInput())
                .intentCode(intentCode)
                .context(extractedParams != null ? extractedParams : request.getContext())
                .sessionId(request.getSessionId())
                .previewOnly(request.getPreviewOnly())
                .forceExecute(true)
                .build();

        return executeWithTrustedActor(trustedActor,
                () -> orchestrator.executeWithExplicitIntent(factoryId, subRequest, userId, userRole));
    }

    private List<IntentExecuteResponse> executeMultiIntentParallel(MultiIntentResult multiResult,
                                                                     IntentExecuteRequest originalRequest,
                                                                     String factoryId,
                                                                     Long userId,
                                                                     String userRole,
                                                                     AuthenticatedActor trustedActor) {
        log.info("并行执行 {} 个意图", multiResult.getIntents().size());
        ExecutorService executor = sseStreamingService.getSseExecutor();

        List<CompletableFuture<IntentExecuteResponse>> futures = multiResult.getIntents().stream()
                .map(intent -> CompletableFuture.supplyAsync(RequestLocaleContext.captureSupplier(() ->
                        executeSingleIntentFromMultiResult(intent, originalRequest, factoryId, userId, userRole, trustedActor)),
                        executor
                ))
                .collect(Collectors.toList());

        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();

        return futures.stream()
                .map(CompletableFuture::join)
                .collect(Collectors.toList());
    }

    private List<IntentExecuteResponse> executeMultiIntentSequential(MultiIntentResult multiResult,
                                                                       IntentExecuteRequest originalRequest,
                                                                       String factoryId,
                                                                       Long userId,
                                                                       String userRole,
                                                                       AuthenticatedActor trustedActor) {
        log.info("串行执行 {} 个意图", multiResult.getIntents().size());

        List<MultiIntentResult.SingleIntentMatch> sortedIntents = multiResult.getIntents().stream()
                .sorted((a, b) -> Integer.compare(a.getExecutionOrder(), b.getExecutionOrder()))
                .collect(Collectors.toList());

        List<IntentExecuteResponse> results = new ArrayList<>();
        for (MultiIntentResult.SingleIntentMatch intent : sortedIntents) {
            IntentExecuteResponse result = executeSingleIntentFromMultiResult(
                    intent, originalRequest, factoryId, userId, userRole, trustedActor);
            results.add(result);

            if ("FAILED".equals(result.getStatus())) {
                log.warn("意图执行失败，继续执行下一个: intentCode={}", intent.getIntentCode());
            }
        }
        return results;
    }

    private IntentExecuteResponse executeSingleIntentFromMultiResult(MultiIntentResult.SingleIntentMatch intent,
                                                                       IntentExecuteRequest originalRequest,
                                                                       String factoryId,
                                                                       Long userId,
                                                                       String userRole,
                                                                       AuthenticatedActor trustedActor) {
        log.debug("执行单个意图: intentCode={}, order={}", intent.getIntentCode(), intent.getExecutionOrder());

        Map<String, Object> context = new HashMap<>();
        if (originalRequest.getContext() != null) {
            context.putAll(originalRequest.getContext());
        }
        if (intent.getExtractedParams() != null) {
            context.putAll(intent.getExtractedParams());
        }

        IntentExecuteRequest subRequest = IntentExecuteRequest.builder()
                .userInput(originalRequest.getUserInput())
                .intentCode(intent.getIntentCode())
                .context(context)
                .sessionId(originalRequest.getSessionId())
                .previewOnly(originalRequest.getPreviewOnly())
                .forceExecute(true)
                .build();

        return executeWithTrustedActor(trustedActor,
                () -> orchestrator.executeWithExplicitIntent(factoryId, subRequest, userId, userRole));
    }

    private <T> T executeWithTrustedActor(AuthenticatedActor trustedActor,
                                           java.util.function.Supplier<T> operation) {
        try (AuthenticatedActor.ActorScope ignored = AuthenticatedActor.trustedAsyncScope(trustedActor)) {
            return operation.get();
        }
    }

    // ==================== 响应构建 ====================

    private IntentExecuteResponse buildMultiIntentUserConfirmationResponse(MultiIntentResult multiResult,
                                                                             String factoryId) {
        List<IntentExecuteResponse.SuggestedAction> actions = new ArrayList<>();

        for (MultiIntentResult.SingleIntentMatch intent : multiResult.getIntents()) {
            Map<String, Object> params = new HashMap<>();
            params.put("intentCode", intent.getIntentCode());
            params.put("forceExecute", true);
            if (intent.getExtractedParams() != null) {
                params.putAll(intent.getExtractedParams());
            }

            actions.add(IntentExecuteResponse.SuggestedAction.builder()
                    .actionCode(intent.getIntentCode())
                    .actionName(intent.getIntentName())
                    // 副标题只给人话: 不显示「置信度: xx%」(识别分数不是给一线看的), 也不贴 LLM 的识别理由
                    // (那是内部推理文本, 可能带意图码)。按钮只留功能名。规则见 ClarificationButtonText。
                    .endpoint("/api/mobile/" + factoryId + "/ai-intents/execute")
                    .parameters(params)
                    .build());
        }

        Map<String, Object> allParams = new HashMap<>();
        allParams.put("executeAll", true);
        allParams.put("intents", multiResult.getIntents().stream()
                .map(MultiIntentResult.SingleIntentMatch::getIntentCode)
                .collect(Collectors.toList()));

        actions.add(IntentExecuteResponse.SuggestedAction.builder()
                .actionCode("EXECUTE_ALL")
                .actionName("全部执行")
                .description("依次执行所有识别到的意图")
                .endpoint("/api/mobile/" + factoryId + "/ai-intents/execute-multi")
                .parameters(allParams)
                .build());

        String message = multiResult.getReasoning() != null ?
                multiResult.getReasoning() :
                String.format("检测到 %d 个意图，请确认要执行的操作", multiResult.getIntents().size());

        List<String> intentCodes = multiResult.getIntents().stream()
                .map(MultiIntentResult.SingleIntentMatch::getIntentCode)
                .filter(java.util.Objects::nonNull)
                .collect(Collectors.toList());
        MultiIntentResult.SingleIntentMatch first = multiResult.getIntents().get(0);
        return IntentExecuteResponse.builder()
                .intentRecognized(true)
                .status("NEED_CONFIRMATION")
                // B684: 卡片轮要带意图与引用, 用户确认后飞轮才能把这一轮记 CONFIRMED
                .intentCode(first.getIntentCode())
                .intentName(first.getIntentName())
                .sourceTurnId(java.util.UUID.randomUUID().toString())
                .message(message)
                .suggestedActions(actions)
                .multiIntentResult(true)
                .metadata(Map.of(
                        "multiIntent", true,
                        "intentCodes", intentCodes,
                        "intentCount", multiResult.getIntents().size(),
                        "executionStrategy", multiResult.getExecutionStrategy().name(),
                        "overallConfidence", multiResult.getOverallConfidence(),
                        "requiresConfirmation", true
                ))
                .executedAt(LocalDateTime.now())
                .build();
    }

    /** 「执行: 描述」; 描述为空或是开发者备注时不显示副标题 (旧写法会显示「执行: null」)。 */
    private static String describeForButton(String description) {
        String subtitle = ClarificationButtonText.subtitle(description);
        return subtitle == null ? null : "执行: " + subtitle;
    }

    private IntentExecuteResponse buildMultiIntentConfirmationResponse(IntentMatchResult intentResult) {
        List<IntentExecuteResponse.SuggestedAction> actions = new ArrayList<>();

        if (intentResult.getBestMatch() != null) {
            actions.add(IntentExecuteResponse.SuggestedAction.builder()
                    .actionCode(intentResult.getBestMatch().getIntentCode())
                    .actionName(intentResult.getBestMatch().getIntentName())
                    .description(describeForButton(intentResult.getBestMatch().getDescription()))
                    .build());
        }

        if (intentResult.getAdditionalIntents() != null) {
            for (IntentMatchResult.IntentMatch intent : intentResult.getAdditionalIntents()) {
                actions.add(IntentExecuteResponse.SuggestedAction.builder()
                        .actionCode(intent.getIntentCode())
                        .actionName(intent.getIntentName())
                        .description(ClarificationButtonText.subtitle(intent.getReasoning()))
                        .build());
            }
        }

        com.cretas.aims.entity.config.AIIntentConfig best = intentResult.getBestMatch();
        return IntentExecuteResponse.builder()
                .status("NEED_CONFIRMATION")
                // B684: 卡片轮要带意图与引用, 用户确认后飞轮才能把这一轮记 CONFIRMED
                .intentCode(best == null ? null : best.getIntentCode())
                .intentName(best == null ? null : best.getIntentName())
                .sourceTurnId(java.util.UUID.randomUUID().toString())
                .message("检测到多个意图，请确认要执行的操作")
                .suggestedActions(actions)
                .metadata(Map.of(
                        "multiIntent", true,
                        "intentCodes", actions.stream().map(IntentExecuteResponse.SuggestedAction::getActionCode)
                                .filter(java.util.Objects::nonNull).collect(Collectors.toList()),
                        "intentCount", actions.size(),
                        "confidence", intentResult.getConfidence()
                ))
                .executedAt(LocalDateTime.now())
                .build();
    }

    private IntentExecuteResponse mergeMultiIntentExecutionResults(List<IntentExecuteResponse> results,
                                                                     MultiIntentResult multiResult) {
        if (results == null || results.isEmpty()) {
            return IntentExecuteResponse.builder()
                    .intentRecognized(true)
                    .status("FAILED")
                    .message("没有意图被执行")
                    .multiIntentResult(true)
                    .executedAt(LocalDateTime.now())
                    .build();
        }

        long successCount = results.stream()
                .filter(r -> "SUCCESS".equals(r.getStatus()) || "COMPLETED".equals(r.getStatus()))
                .count();
        long failedCount = results.stream()
                .filter(r -> "FAILED".equals(r.getStatus()))
                .count();

        Map<String, Object> mergedData = new HashMap<>();
        List<Map<String, Object>> intentResults = new ArrayList<>();

        for (int i = 0; i < results.size(); i++) {
            IntentExecuteResponse result = results.get(i);
            Map<String, Object> intentResultMap = new HashMap<>();
            intentResultMap.put("intentCode", result.getIntentCode());
            intentResultMap.put("intentName", result.getIntentName());
            intentResultMap.put("status", result.getStatus());
            intentResultMap.put("message", result.getMessage());
            intentResultMap.put("data", result.getResultData());

            if (i < multiResult.getIntents().size()) {
                MultiIntentResult.SingleIntentMatch originalIntent = multiResult.getIntents().get(i);
                intentResultMap.put("confidence", originalIntent.getConfidence());
                intentResultMap.put("executionOrder", originalIntent.getExecutionOrder());
            }
            intentResults.add(intentResultMap);
        }
        mergedData.put("intentResults", intentResults);

        String summary = results.stream()
                .map(IntentExecuteResponse::getMessage)
                .filter(msg -> msg != null && !msg.isEmpty())
                .collect(Collectors.joining("; "));

        String overallStatus;
        if (successCount == results.size()) {
            overallStatus = "COMPLETED";
        } else if (failedCount == results.size()) {
            overallStatus = "FAILED";
        } else {
            overallStatus = "PARTIAL_SUCCESS";
        }

        return IntentExecuteResponse.builder()
                .intentRecognized(true)
                .status(overallStatus)
                .message(summary.isEmpty() ?
                        String.format("多意图执行完成: %d 成功, %d 失败", successCount, failedCount) :
                        summary)
                .resultData(mergedData)
                .multiIntentResult(true)
                .metadata(Map.of(
                        "multiIntent", true,
                        "intentCount", results.size(),
                        "successCount", successCount,
                        "failedCount", failedCount,
                        "executionStrategy", multiResult.getExecutionStrategy().name()
                ))
                .executedAt(LocalDateTime.now())
                .build();
    }

    private IntentExecuteResponse mergeMultiIntentResultsFromMatchResult(List<IntentExecuteResponse> results,
                                                                          IntentMatchResult intentResult) {
        boolean allSuccess = results.stream()
                .allMatch(r -> "COMPLETED".equals(r.getStatus()) || "SUCCESS".equals(r.getStatus()));

        Map<String, Object> mergedData = new java.util.LinkedHashMap<>();
        List<IntentMatchResult.IntentMatch> intents = intentResult.getAdditionalIntents();

        for (int i = 0; i < results.size() && i < (intents != null ? intents.size() : 0); i++) {
            IntentExecuteResponse result = results.get(i);
            String intentCode = intents.get(i).getIntentCode();
            mergedData.put(intentCode, result.getResultData());
        }

        String summary = results.stream()
                .map(IntentExecuteResponse::getMessage)
                .filter(java.util.Objects::nonNull)
                .collect(Collectors.joining("; "));

        return IntentExecuteResponse.builder()
                .status(allSuccess ? "COMPLETED" : "PARTIAL_SUCCESS")
                .message(summary.isEmpty() ? "多意图执行完成" : summary)
                .resultData(mergedData)
                .multiIntentResult(true)
                .metadata(Map.of(
                        "multiIntent", true,
                        "intentCount", results.size()
                ))
                .executedAt(LocalDateTime.now())
                .build();
    }
}

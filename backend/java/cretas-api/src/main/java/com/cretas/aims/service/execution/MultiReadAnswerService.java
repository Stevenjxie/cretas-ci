package com.cretas.aims.service.execution;

import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.service.intent.IntentAccessModeFilter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * WEIMEI-ASK-1212: 一句话同时要几项只读数据 (「10月一共生产了多少批，总产量多少公斤」= 批次数 + 产量)。
 *
 * <p>Python 决策层判定「要用这一组只读功能各查一项」时, 识别结果带 {@code isMultiIntent} + {@code additionalIntents}
 * 与 {@code timingMs.multiReadExecute = 1}。这里逐项走 {@link IntentExecutionOrchestrator#executeWithExplicitIntent}
 * (与用户点澄清按钮同一条路: 意图权限闸、读工具遮价 {@code ToolReadPriceGuard}、调用者价格视图全照旧), 再把各项回答
 * 按顺序合成一条。⛔ 不看原话、不放宽任何金额 / 价格可见范围。
 *
 * <p>只要有一项按 Java 自己的工具登记是写 (或认不出), 整组不执行, 返回 null 让流式管线按单项原流程走
 * (bestMatch 照常再过写确认); 任何一项回成要确认 / 要补参数 / 预览这类需要用户再动一步的状态, 也返回 null。
 */
@Slf4j
@Component
public class MultiReadAnswerService {

    static final String MARKER = "multiReadExecute";
    static final int MAX_READS = 3;
    private static final Set<String> ANSWER_STATUSES = Set.of("COMPLETED", "SUCCESS", "NO_PERMISSION", "NO_DATA");

    private final IntentExecutionOrchestrator orchestrator;
    private final IntentAccessModeFilter accessModeFilter;

    @Autowired
    public MultiReadAnswerService(@Lazy IntentExecutionOrchestrator orchestrator,
                                  @Autowired(required = false) IntentAccessModeFilter accessModeFilter) {
        this.orchestrator = orchestrator;
        this.accessModeFilter = accessModeFilter;
    }

    /** 识别结果是不是 Python 交来的「几项只读一起答」(只看结构化标记, 不看原话)。 */
    static boolean requested(IntentMatchResult match) {
        return match != null && match.getBestMatch() != null
                && Boolean.TRUE.equals(match.getIsMultiIntent())
                && match.getAdditionalIntents() != null && !match.getAdditionalIntents().isEmpty()
                && match.getTimingMs() != null && Long.valueOf(1L).equals(match.getTimingMs().get(MARKER));
    }

    /** 要执行的意图码 (bestMatch 在前, 去重); 不足 2 项或超过上限 ⇒ 空表。 */
    static List<String> codes(IntentMatchResult match) {
        Set<String> codes = new LinkedHashSet<>();
        codes.add(match.getBestMatch().getIntentCode());
        for (IntentMatchResult.IntentMatch extra : match.getAdditionalIntents()) {
            if (extra != null && extra.getIntentCode() != null && !extra.getIntentCode().isBlank()) {
                codes.add(extra.getIntentCode());
            }
        }
        codes.remove(null);
        return codes.size() < 2 || codes.size() > MAX_READS ? List.of() : List.copyOf(codes);
    }

    /**
     * @return 合成的一条回答; null = 不适用 (不是多项只读 / 有写 / 某项要用户再动一步), 调用方按单项原流程继续。
     */
    public IntentExecuteResponse answer(String factoryId, IntentExecuteRequest request, IntentMatchResult match,
                                        Long userId, String userRole) {
        if (!requested(match) || accessModeFilter == null) {
            return null;
        }
        List<String> codes = codes(match);
        if (codes.isEmpty()) {
            return null;
        }
        for (String code : codes) {
            if (accessModeFilter.isWriteIntent(factoryId, code)) {
                log.info("[multi-read] 组里有写意图, 不合并执行: factoryId={}, codes={}", factoryId, codes);
                return null;
            }
        }
        List<IntentExecuteResponse> parts = new ArrayList<>();
        for (String code : codes) {
            IntentExecuteRequest sub = IntentExecuteRequest.builder()
                    .userInput(request.getUserInput())
                    .intentCode(code)
                    .mode(request.getMode())
                    .recognitionHistory(request.getRecognitionHistory())
                    .build();
            IntentExecuteResponse part = orchestrator.executeWithExplicitIntent(factoryId, sub, userId, userRole);
            if (part == null || part.getStatus() == null || !ANSWER_STATUSES.contains(part.getStatus())
                    || part.getMessage() == null || part.getMessage().isBlank()) {
                log.info("[multi-read] 一项回答不是终态, 回到单项流程: factoryId={}, code={}, status={}",
                        factoryId, code, part == null ? null : part.getStatus());
                return null;
            }
            parts.add(part);
        }
        return merge(match, parts);
    }

    static IntentExecuteResponse merge(IntentMatchResult match, List<IntentExecuteResponse> parts) {
        List<IntentExecuteResponse.SingleIntentResponse> subResults = new ArrayList<>();
        List<String> messages = new ArrayList<>();
        List<String> formatted = new ArrayList<>();
        String status = "COMPLETED";
        for (int i = 0; i < parts.size(); i++) {
            IntentExecuteResponse part = parts.get(i);
            messages.add(part.getMessage());
            formatted.add(part.getFormattedText() == null || part.getFormattedText().isBlank()
                    ? part.getMessage() : part.getFormattedText());
            if ("COMPLETED".equals(status) && !"COMPLETED".equals(part.getStatus())
                    && !"SUCCESS".equals(part.getStatus())) {
                status = part.getStatus();   // 有一项没答出数 (无权限 / 无数据): 整条不标成全部成功
            }
            // data 不带: 各项回答已按调用者价格视图写成文字, 合成回答不再多出一份原始结果
            subResults.add(IntentExecuteResponse.SingleIntentResponse.builder()
                    .intentCode(part.getIntentCode())
                    .intentName(part.getIntentName())
                    .status(part.getStatus())
                    .message(part.getMessage())
                    .executionOrder(i + 1)
                    .build());
        }
        IntentExecuteResponse first = parts.get(0);
        return IntentExecuteResponse.builder()
                .intentRecognized(true)
                .intentCode(first.getIntentCode())
                .intentName(first.getIntentName())
                .intentCategory(first.getIntentCategory())
                .confidence(match.getConfidence())
                .matchMethod(match.getMatchMethod() == null ? null : match.getMatchMethod().name())
                .aiMode("READ")
                .status(status)
                .message(String.join("\n\n", messages))
                .formattedText(String.join("\n\n", formatted))
                .multiIntentResult(true)
                .subResults(subResults)
                .metadata(Map.of(MARKER, parts.stream().map(IntentExecuteResponse::getIntentCode)
                        .filter(Objects::nonNull).toList()))
                .executedAt(LocalDateTime.now())
                .build();
    }
}

package com.cretas.aims.service.intent.flywheel;

import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.entity.intent.IntentFlywheelTurn;
import com.cretas.aims.entity.intent.IntentFlywheelTurn.Entry;
import com.cretas.aims.entity.intent.IntentFlywheelTurn.InputKind;
import com.cretas.aims.entity.intent.IntentFlywheelTurn.SecrecyMode;
import com.cretas.aims.repository.intent.IntentFlywheelTurnRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 意图飞轮 (INTENT-DISTILL-20261111): 线上 AI 对话每一轮写一条 {@code ai_intent_flywheel_turns},
 * 并用下一轮回填上一轮的用户反应 ({@link FlywheelReactionRules})。
 *
 * <p>唯一写入点: 普通入口 {@code IntentExecutorServiceImpl.execute} / 确认入口 {@code confirm},
 * 流式入口 {@code SseStreamingService.executeStream}。Python 决策层不写库, 它的决策痕迹随识别结果带回
 * ({@code IntentMatchResult.decisionTrace}), 统一在这里落 —— 一处写, 不两份漂。</p>
 *
 * <p>写入在单线程后台队列上做 (脱敏要查名单, 不占用户请求的时间), 同一进程内按到达顺序写, 反应回填看得到上一轮。
 * 写失败 / 队列满<b>不影响用户请求, 但不静默</b>: WARN 日志 + 计数 {@code cretas.ai.flywheel.turns{result}}
 * (recorded / failed / dropped)。保密厂原文没留 (没配密钥) 计 {@code cretas.ai.flywheel.raw_not_kept{reason}}。</p>
 */
@Slf4j
@Component
public class IntentFlywheelRecorder {

    static final String METRIC_TURNS = "cretas.ai.flywheel.turns";
    static final String METRIC_RAW_NOT_KEPT = "cretas.ai.flywheel.raw_not_kept";
    static final String METRIC_REACTIONS = "cretas.ai.flywheel.reactions";
    /** 像客户 / 单位称呼但本厂名单里没有 (没替换) 的次数。 */
    static final String METRIC_UNMATCHED = "cretas.ai.flywheel.unmatched_names";
    static final int MAX_TEXT = 2000;

    private final IntentFlywheelTurnRepository repository;
    private final FlywheelTextProtector protector;
    private final ObjectMapper objectMapper;
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(
            1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1024), runnable -> {
                Thread thread = new Thread(runnable, "intent-flywheel");
                thread.setDaemon(true);
                return thread;
            });
    private final AtomicLong recorded = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();

    @Value("${cretas.ai.flywheel.enabled:true}")
    private boolean enabled = true;

    /** 测试用: 直接在调用线程上写 (生产为 false)。 */
    private boolean synchronous;

    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    @Autowired(required = false)
    private com.cretas.aims.service.consent.TrainingConsentService trainingConsent;

    @Autowired(required = false)
    private com.cretas.aims.repository.intent.IntentPreviewTokenRepository previewTokens;

    public IntentFlywheelRecorder(IntentFlywheelTurnRepository repository, FlywheelTextProtector protector,
                                  ObjectMapper objectMapper) {
        this.repository = repository;
        this.protector = protector;
        this.objectMapper = objectMapper;
        executor.allowCoreThreadTimeOut(true);
    }

    void setSynchronous(boolean synchronous) {
        this.synchronous = synchronous;
    }

    void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public long recordedCount() { return recorded.get(); }

    public long failedCount() { return failed.get(); }

    public long droppedCount() { return dropped.get(); }

    /** 一轮在本线程上要记的东西 (入口线程上取快照, 后台线程上处理)。 */
    record Draft(Entry entry, InputKind inputKind, String factoryId, Long userId, String sessionId, String userInput,
                 String requestedIntentCode, FlywheelDecisionAnalysis.Decision decision, String finalStatus,
                 String responseIntentCode, String confirmDigest, String turnId, long latencyMs, LocalDateTime at) {
    }

    /** 入口调用; 从不抛。 */
    public void recordTurn(Entry entry, String factoryId, Long userId, IntentExecuteRequest request,
                           IntentExecuteResponse response, IntentFlywheelTurnContext.Turn turn, long latencyMs) {
        if (!enabled) {
            return;
        }
        Draft draft;
        try {
            if (factoryId == null || factoryId.isBlank() || request == null) {
                return;     // 没有工厂就没有可判的保密开关, 也不知道归谁: 不记 (不是失败)
            }
            if (demoFactories.contains(factoryId.trim()) || userId == null || userId < 0) {
                return;     // 公开演示 / 匿名 / 合成身份 (userId<0) 的对话不是真实使用, 不进飞轮
            }
            if (Boolean.TRUE.equals(request.getPreviewOnly())) {
                return;     // 只预览不执行: 两入口都不记
            }
            String requested = blankToNull(request.getIntentCode());
            InputKind kind = inputKind(request, requested);
            String sessionId = blankToNull(request.getSessionId());
            if (sessionId == null && response != null) sessionId = blankToNull(response.getSessionId());
            String digest = response == null || response.getConfirmableAction() == null ? null
                    : blankToNull(response.getConfirmableAction().getCommandDigest());
            FlywheelDecisionAnalysis.Decision decision = FlywheelDecisionAnalysis.analyse(turn, requested, response);
            if (kind == InputKind.FOLLOWUP) {
                decision = new FlywheelDecisionAnalysis.Decision(FOLLOWUP_SOURCE, decision.path(), decision.action(),
                        decision.intentCode(), decision.confidence(), decision.candidates(), decision.optionSetHash());
            }
            draft = new Draft(entry, kind, factoryId, userId, sessionId, request.getUserInput(), requested,
                    decision,
                    response == null || response.getStatus() == null ? "UNKNOWN" : response.getStatus(),
                    response == null ? null : blankToNull(response.getIntentCode()),
                    digest, response == null ? null : response.getSourceTurnId(), Math.max(0, latencyMs), LocalDateTime.now());
        } catch (RuntimeException e) {
            count("failed");
            failed.incrementAndGet();
            log.warn("[flywheel] 准备记录失败 (不影响回答): factory={}, reason={}", factoryId, errorKind(e));
            return;
        }
        submit(() -> persist(draft), factoryId);
    }

    /** 流式卡片轮在流结束时才写, 客户端可能在那之前已拿到卡去铸预览票: 允许卡轮比票晚这么久。 */
    static final java.time.Duration UNREFERENCED_CARD_SKEW = java.time.Duration.ofMinutes(2);
    /** 没带引用的令牌只回看铸票前这么久的卡片: 令牌只活 300 秒, 30 分钟窗口会把用户早先没理的旧卡记成 CONFIRMED (B684 复审 nit 1)。 */
    static final java.time.Duration UNREFERENCED_CARD_LOOKBACK = java.time.Duration.ofMinutes(10);

    static final String METRIC_CONFIRM_UNREFERENCED = "cretas.ai.flywheel.confirm_unreferenced";

    /** 无引用令牌找卡的结果: 恰好一张才算 labelled; 0 张 none; ≥2 张 ambiguous (不猜)。 */
    static String unreferencedOutcome(int eligibleCards) {
        if (eligibleCards == 1) return "labelled";
        return eligibleCards == 0 ? "none" : "ambiguous";
    }

    private void countUnreferenced(String outcome) {
        log.info("[flywheel] unreferenced confirmation outcome={}", outcome);
        if (meterRegistry != null) {
            try {
                meterRegistry.counter(METRIC_CONFIRM_UNREFERENCED, "outcome", outcome).increment();
            } catch (RuntimeException ignored) {
                // 计数失败不影响记录
            }
        }
    }

    /** 确认入口: 用户点了确认卡 → 出这张卡的那一轮记 CONFIRMED。从不抛。 */
    public void recordConfirm(String factoryId, String commandDigest) {
        recordConfirm(factoryId, null, commandDigest, null);
    }

    public void recordConfirm(String factoryId, Long userId, String commandDigest, String token) {
        if (!enabled || factoryId == null || commandDigest == null || commandDigest.isBlank()) {
            return;
        }
        submit(() -> {
            // 还没判过的, 或中间插了一句被判成「跳过」的卡片轮, 后来真确认了都改记 CONFIRMED (B600 N7)
            var matching = repository.findConfirmableByDigest(factoryId, commandDigest,
                    IntentFlywheelTurn.Reaction.CONFIRM_SKIPPED, PageRequest.of(0, 1));
            if (!matching.isEmpty()) {
                var t = matching.get(0);
                t.setReaction(IntentFlywheelTurn.Reaction.CONFIRMED);
                t.setReactionTurnId(null);
                t.setReactedAt(LocalDateTime.now());
                repository.save(t);
                countReaction(IntentFlywheelTurn.Reaction.CONFIRMED);
            } else if (previewTokens != null && token != null && userId != null) {
                previewTokens.findByToken(token)
                        .filter(t -> factoryId.equals(t.getFactoryId()) && factoryId.equals(t.getTenantId())
                                && userId.equals(t.getUserId())
                                && t.getIntentCode() != null)
                        .ifPresent(t -> {
                            String digest = t.getCommandDigest() == null || t.getCommandDigest().isBlank()
                                    ? commandDigest : t.getCommandDigest();
                            // 引用是客户端带回的: 只认出了确认卡、且卡片意图与令牌意图一致的本人轮次 (B600 N8)
                            String sourceTurnId = t.getSourceTurnId();
                            if (sourceTurnId == null) {
                                // B684: 客户端没带引用 (web-admin 从不带; 生产 0/545 卡轮有引用), 由服务端按令牌自己
                                // 持有的 工厂+本人+意图+铸票时间 找还没判的确认卡。CONFIRMED 会进训练/评测数据, 错标比缺标更糟:
                                // 只有恰好一张候选才落标, 0 张或 ≥2 张一律不标 (卡片轮不存工具参数, 无法再按参数做身份核对)。
                                LocalDateTime minted = t.getCreatedAt() == null ? LocalDateTime.now() : t.getCreatedAt();
                                var cards = repository.findCardsForUnreferencedToken(factoryId, userId, t.getIntentCode(),
                                        FlywheelReactionRules.CONFIRM_STATUSES, IntentFlywheelTurn.Reaction.CONFIRM_SKIPPED,
                                        minted.minus(UNREFERENCED_CARD_LOOKBACK), minted.plus(UNREFERENCED_CARD_SKEW),
                                        PageRequest.of(0, 2));
                                String outcome = unreferencedOutcome(cards.size());
                                if (!"labelled".equals(outcome)) {
                                    countUnreferenced(outcome);
                                    return;
                                }
                                sourceTurnId = cards.get(0).getTurnId();
                                countUnreferenced(outcome);
                            }
                            if (repository.confirmSourceTurn(sourceTurnId, factoryId, userId, t.getIntentCode(),
                                    FlywheelReactionRules.CONFIRM_STATUSES, IntentFlywheelTurn.Reaction.CONFIRM_SKIPPED,
                                    IntentFlywheelTurn.Reaction.CONFIRMED, digest, LocalDateTime.now()) == 1) {
                                countReaction(IntentFlywheelTurn.Reaction.CONFIRMED);
                            } else {
                                log.warn("[flywheel] confirmation source turn was not eligible or not found");
                            }
                        });
            }
        }, factoryId);
    }

    private void submit(Runnable work, String factoryId) {
        Runnable guarded = () -> {
            try {
                work.run();
            } catch (RuntimeException e) {
                failed.incrementAndGet();
                count("failed");
                log.warn("[flywheel] 写记录失败 (不影响回答): factory={}, reason={}", factoryId, errorKind(e));
            }
        };
        if (synchronous) {
            guarded.run();
            return;
        }
        try {
            executor.execute(guarded);
        } catch (RejectedExecutionException e) {
            dropped.incrementAndGet();
            count("dropped");
            log.warn("[flywheel] 队列满, 本轮记录丢弃: factory={}", factoryId);
        }
    }

    void persist(Draft d) {
        List<IntentFlywheelTurn> recent = d.sessionId() == null || d.userId() == null ? List.of()
                : repository.findTop3ByFactoryIdAndUserIdAndSessionIdAndCreatedAtAfterOrderByIdDesc(
                        d.factoryId(), d.userId(), d.sessionId(), d.at().minus(FlywheelReactionRules.WINDOW));

        String sessionKey = d.sessionId() == null ? null : d.factoryId() + "|" + d.userId() + "|" + d.sessionId();
        FlywheelTextProtector.Protected p = protector.protect(d.factoryId(), sessionKey, clip(d.userInput()));

        IntentFlywheelTurn t = new IntentFlywheelTurn();
        t.setTurnId(d.turnId() == null ? UUID.randomUUID().toString() : d.turnId());
        t.setFactoryId(d.factoryId());
        t.setUserId(d.userId());
        t.setSessionId(d.sessionId());
        t.setEntry(d.entry());
        t.setInputKind(d.inputKind());
        t.setCatalogVersion(FlywheelDecisionAnalysis.CATALOG_VERSION);
        t.setOptionSetHash(clip(d.decision().optionSetHash(), 80));
        t.setSecrecyMode(p.mode());
        t.setUserInput(p.rawInput());
        t.setUserInputExport(p.exportInput());
        t.setUserInputCipher(p.inputCipher());
        if (p.mode() == SecrecyMode.PLAIN) {
            t.setContextSummary(contextSummary(recent, false));
        }
        if (p.mode() != SecrecyMode.TEXT_DROPPED) {
            // 保密厂的上下文只能由已脱敏的前几轮拼: 前几轮写入时还是 PLAIN (中途开了保密) 的不抄它的导出列
            t.setContextExport(contextSummary(p.mode() == SecrecyMode.PLAIN ? recent
                    : recent.stream().filter(r -> r.getSecrecyMode() == SecrecyMode.REDACTED).toList(), true));
        }
        t.setRequestedIntentCode(clip(d.requestedIntentCode(), 100));
        t.setDecisionSource(d.decision().source());
        t.setDecisionPath(json(corpusDecisionPath(d)));
        t.setDecisionAction(d.decision().action());
        t.setDecidedIntentCode(clip(d.decision().intentCode(), 100));
        t.setConfidence(d.decision().confidence() == null || d.decision().confidence().isNaN() ? null
                : BigDecimal.valueOf(Math.max(0, Math.min(1, d.decision().confidence()))).setScale(4, RoundingMode.HALF_UP));
        t.setCandidatesJson(d.decision().candidates().isEmpty() ? null : json(d.decision().candidates()));
        t.setRedactionJson(p.stats().isEmpty() ? null : json(p.stats()));
        t.setFinalStatus(clip(d.finalStatus(), 40));
        t.setResponseIntentCode(clip(d.responseIntentCode(), 100));
        t.setConfirmDigest(clip(d.confirmDigest(), 128));
        t.setLatencyMs((int) Math.min(Integer.MAX_VALUE, d.latencyMs()));
        t.setCreatedAt(d.at());
        repository.save(t);
        recorded.incrementAndGet();
        count("recorded");
        if (p.rawNotKeptReason() != null && meterRegistry != null) {
            meterRegistry.counter(METRIC_RAW_NOT_KEPT, "reason", p.rawNotKeptReason()).increment();
        }
        Integer unmatched = p.stats().get("unmatchedNameLike");
        if (unmatched != null && meterRegistry != null) {
            meterRegistry.counter(METRIC_UNMATCHED, "mode", p.mode().name()).increment(unmatched);
        }

        // 回填上一轮的反应 (同会话、窗口内、还没判过的那一轮)
        if (!recent.isEmpty()) {
            IntentFlywheelTurn prev = recent.get(0);
            if (prev.getReaction() == null) {
                FlywheelReactionRules.Verdict v = FlywheelReactionRules.judge(prev, candidateCodes(prev), t);
                if (v != null) {
                    prev.setReaction(v.reaction());
                    prev.setReactionOptionRank(v.optionRank());
                    prev.setReactionTurnId(t.getTurnId());
                    prev.setReactedAt(d.at());
                    repository.save(prev);
                    countReaction(v.reaction());
                }
            }
        }
    }

    private Map<String, Object> corpusDecisionPath(Draft draft) {
        Map<String, Object> path = draft.decision().path();
        if (!(path.get("python") instanceof Map<?, ?> trace) || !trace.containsKey("aiLevel")
                || (trainingConsent != null && trainingConsent.isAuthorized(draft.factoryId()))) {
            return path;
        }
        var permitted = new LinkedHashMap<>(trace);
        permitted.remove("aiLevel");
        var filtered = new LinkedHashMap<>(path);
        filtered.put("python", permitted);
        return filtered;
    }

    /** 最近两轮 (旧的在前): 「[意图|状态] 话」。导出版用各轮的导出文本, 原文版用原文。 */
    private static String contextSummary(List<IntentFlywheelTurn> recentNewestFirst, boolean export) {
        if (recentNewestFirst.isEmpty()) {
            return null;
        }
        List<IntentFlywheelTurn> two = new ArrayList<>(recentNewestFirst.subList(0, Math.min(2, recentNewestFirst.size())));
        Collections.reverse(two);
        StringBuilder sb = new StringBuilder();
        for (IntentFlywheelTurn prev : two) {
            String text = export ? prev.getUserInputExport() : prev.getUserInput();
            String intent = prev.getResponseIntentCode() != null ? prev.getResponseIntentCode() : prev.getDecidedIntentCode();
            if (sb.length() > 0) sb.append('\n');
            sb.append('[').append(intent == null ? "-" : intent).append('|').append(prev.getFinalStatus()).append("] ")
                    .append(text == null ? "<无文本>" : text);
        }
        return clip(sb.toString());
    }

    private List<String> candidateCodes(IntentFlywheelTurn prev) {
        List<String> codes = new ArrayList<>();
        if (prev.getCandidatesJson() == null) {
            return codes;
        }
        try {
            List<Map<String, Object>> list = objectMapper.readValue(prev.getCandidatesJson(), new TypeReference<>() { });
            for (Map<String, Object> m : list) {
                if (m.get("code") != null) codes.add(String.valueOf(m.get("code")));
            }
        } catch (Exception e) {
            log.debug("[flywheel] candidates_json unreadable: {}", e.toString());
        }
        return codes;
    }

    private String json(Object o) {
        if (o == null) return null;
        try {
            return objectMapper.writeValueAsString(o);
        } catch (Exception e) {
            return null;
        }
    }

    private void count(String result) {
        if (meterRegistry != null) {
            try {
                meterRegistry.counter(METRIC_TURNS, "result", result).increment();
            } catch (RuntimeException ignored) {
                // 计数失败不影响记录
            }
        }
    }

    private void countReaction(IntentFlywheelTurn.Reaction r) {
        if (meterRegistry != null) {
            try {
                meterRegistry.counter(METRIC_REACTIONS, "reaction", r.name()).increment();
            } catch (RuntimeException ignored) {
                // 计数失败不影响记录
            }
        }
    }

    /** 与 {@code DemoReadOnlyInterceptor} 同一份配置 ({@code cretas.demo.factory-ids}, 同一 fallback)。 */
    static final String DEMO_FACTORY_IDS_DEFAULT = "DEMO_REST,DEMO_FACTORY2,F_DEMO";
    private java.util.Set<String> demoFactories = parseDemoFactories(DEMO_FACTORY_IDS_DEFAULT);

    @Value("${cretas.demo.factory-ids:" + DEMO_FACTORY_IDS_DEFAULT + "}")
    void setDemoFactoryIds(String csv) {
        this.demoFactories = parseDemoFactories(csv);
    }

    /** 配置名单之外固定并上 F_DEMO: 防 CRETAS_DEMO_FACTORY_IDS 被设成空串时公开演示进飞轮。 */
    static final String ALWAYS_DEMO = "F_DEMO";

    static java.util.Set<String> parseDemoFactories(String csv) {
        java.util.Set<String> out = new java.util.HashSet<>();
        out.add(ALWAYS_DEMO);
        if (csv != null) {
            for (String id : csv.split(",")) {
                if (!id.isBlank()) out.add(id.trim());
            }
        }
        return java.util.Set.copyOf(out);
    }
    /** 确认入口这些状态才算「确认后办成了」。 */
    public static final java.util.Set<String> CONFIRMED_STATUSES = java.util.Set.of("COMPLETED", "SUCCESS");
    static final String FOLLOWUP_SOURCE = "FOLLOWUP";

    /**
     * BUTTON = 用户点了一个意图按钮; FOLLOWUP = 程序带着意图续上一步 (参数确认后执行 / 强制执行 / 跳过补槽 / 带了参数),
     * 不是用户的选择, 不能当「点了哪个候选」训练。
     */
    static InputKind inputKind(IntentExecuteRequest request, String requested) {
        if (requested == null) {
            return InputKind.TEXT;
        }
        boolean programmatic = Boolean.TRUE.equals(request.getForceExecute())
                || Boolean.TRUE.equals(request.getSkipSlotFilling())
                || (request.getContext() != null && !request.getContext().isEmpty());
        return programmatic ? InputKind.FOLLOWUP : InputKind.BUTTON;
    }

    /** 日志只带错误类型 / 约束名, 不带整行 (异常消息里可能有原文)。 */
    public static String errorKind(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String constraint = null;
        if (root.getMessage() != null) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(ck_aift_[a-z_]+|uk_aift_[a-z_]+)").matcher(root.getMessage());
            if (m.find()) {
                constraint = m.group(1);
            }
        }
        return e.getClass().getSimpleName() + (root != e ? "/" + root.getClass().getSimpleName() : "")
                + (constraint == null ? "" : " constraint=" + constraint);
    }

    /** 进程退出: 最多等 5 秒写完队列; 没写完的计入 dropped。 */
    @jakarta.annotation.PreDestroy
    void shutdown() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                int left = executor.shutdownNow().size();
                dropped.addAndGet(left);
                count("dropped", left);
                log.warn("[flywheel] 退出时 {} 条记录没写完, 计入 dropped", left);
            }
        } catch (InterruptedException e) {
            int left = executor.shutdownNow().size();
            dropped.addAndGet(left);
            count("dropped", left);
            Thread.currentThread().interrupt();
        }
    }

    private void count(String result, int n) {
        if (meterRegistry != null && n > 0) {
            try {
                meterRegistry.counter(METRIC_TURNS, "result", result).increment(n);
            } catch (RuntimeException ignored) {
                // 计数失败不影响
            }
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private static String clip(String s) {
        return clip(s, MAX_TEXT);
    }

    private static String clip(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}

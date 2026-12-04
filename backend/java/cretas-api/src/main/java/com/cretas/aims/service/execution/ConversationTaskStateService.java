package com.cretas.aims.service.execution;

import com.cretas.aims.dto.conversation.ConversationContext;
import com.cretas.aims.entity.conversation.ConversationSession;
import com.cretas.aims.entity.conversation.ConversationSession.RequiredParameter;
import com.cretas.aims.entity.conversation.ConversationSession.SessionStatus;
import com.cretas.aims.repository.conversation.ConversationSessionRepository;
import com.cretas.aims.service.ConversationMemoryService;
import com.cretas.aims.service.secrecy.FactorySecrecyConfig;
import com.cretas.aims.service.secrecy.SecrecyItem;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.context.annotation.Lazy;
import java.util.Arrays;
import java.util.stream.Collectors;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * 服务端持有的任务状态 (INTENT-DISTILL-20261111 第二批, 审阅第 9 节建议 3)。
 *
 * <p><b>不新建状态表</b>: 任务就是现有 {@code conversation_sessions} 里的参数收集会话行。
 * 被打断时这一行转 {@link SessionStatus#SUSPENDED} (挂起时刻、参数来源记在 task_state_json),
 * 本人本厂的 SUSPENDED 行按挂起时刻排成任务栈。已填参数就在原来的 collected_parameters_json 里, 恢复时原样找回。
 *
 * <ul>
 *   <li>栈深上限 {@link #MAX_DEPTH}: 再挂起一个, 最早的那个转 CANCELLED。</li>
 *   <li>过期: 挂起超过 {@link #SUSPENDED_MAX_AGE} 的转 TIMEOUT (读栈时顺手收掉), 与只读续句窗口一致。</li>
 *   <li>恢复只把会话改回 ACTIVE、接着问缺的那一项, <b>不执行任何东西</b>; 补齐后走显式意图,
 *       写操作照常只出确认卡 (预览凭据 + 改前值比对)。被挂起的任务一定还在收集参数, 还没有预览凭据 ——
 *       预览只在参数收齐之后铸, 所以栈里没有「待确认写操作」可复用, 恢复后必然重新预览。</li>
 *   <li>开关 {@code cretas.ai.task-state.enabled} 默认关: 关着时被打断 = 取消 (与改动前逐字相同),
 *       不恢复、不发摘要。回滚 = 关开关。</li>
 * </ul>
 */
@Slf4j
@Service
public class ConversationTaskStateService {

    static final int MAX_DEPTH = 3;
    public static final Duration SUSPENDED_MAX_AGE = Duration.ofMinutes(30);

    private final ConversationSessionRepository sessions;

    @Autowired
    private WriteConversationAdmission writeConversationAdmission;

    @Value("${cretas.ai.task-state.enabled:false}")
    private boolean enabled;

    /** 按工厂白名单 (逗号分隔工厂 ID, 默认空): 全局关时只对名单内的工厂生效。 */
    @Value("${cretas.ai.task-state.factories:}")
    private String factoriesCsv = "";

    @Autowired(required = false)
    private ConversationMemoryService conversationMemoryService;

    @Autowired(required = false)
    private FactorySecrecyConfig secrecy;

    @Autowired(required = false)
    @Lazy
    private ConversationTaskStateService transactionalSelf;

    /** 测试可替换。 */
    Supplier<LocalDateTime> clock = LocalDateTime::now;

    @Autowired
    public ConversationTaskStateService(ConversationSessionRepository sessions) {
        this.sessions = sessions;
    }

    /** 全局开 或 工厂在白名单内。唯一的开关判定入口: 所有调用点都按本次请求/会话的 factoryId 问这里。 */
    public boolean isEnabledFor(String factoryId) {
        if (enabled) return true;
        if (factoryId == null || factoryId.isBlank() || factoriesCsv == null || factoriesCsv.isBlank()) return false;
        for (String id : factoriesCsv.split(",")) {
            if (factoryId.equals(id.strip())) return true;
        }
        return false;
    }

    /**
     * 这一轮开始时, 请求点名的会话是不是一个正在问参数的任务 (本人本厂、ACTIVE、没过期)。
     * 是 → 这一轮不做恢复 (终审 S1: 同一句话既打断又恢复 = 原地吞话)。查询失败按「是」处理 (宁可不恢复)。
     */
    @Transactional(readOnly = true)
    public boolean hasOpenTask(String factoryId, Long userId, String sessionId) {
        if (factoryId == null || userId == null || sessionId == null || sessionId.isBlank()) return false;
        try {
            return sessions.findBySessionIdAndFactoryIdAndUserId(sessionId, factoryId, userId)
                    .filter(ConversationSession::isParameterCollectionMode)
                    .filter(s -> s.getStatus() == SessionStatus.ACTIVE && !s.isExpired())
                    .isPresent();
        } catch (RuntimeException e) {
            log.warn("[TaskState] 查正在问的任务失败, 本轮不恢复: {}", e.getMessage());
            return true;
        }
    }

    void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    void setFactories(String factoriesCsv) {
        this.factoriesCsv = factoriesCsv;
    }

    void setConversationMemoryService(ConversationMemoryService memory) {
        this.conversationMemoryService = memory;
    }

    /** 恢复的结果: 会话 (已回到 ACTIVE) 与要对用户说的话。 */
    public record Resumed(ConversationSession session, String message, boolean denied) {
        public Resumed(ConversationSession session, String message) { this(session, message, false); }
    }

    /**
     * 正在问参数时, 这句话是在回答它、打断它, 还是「继续 + 这个任务本身」(REPEAT: 只把这一问再问一遍,
     * 不挂起、也不另起一份同意图的收集) —— 两个入口都只调这里 ({@link TaskContinuationRule})。
     */
    public TaskContinuationRule.Action classify(ConversationSession active, String input,
                                                Predicate<String> isKnownCommand,
                                                Function<String, Optional<String>> phraseIntent,
                                                Function<String, List<String>> intentNames) {
        List<RequiredParameter> pending = active.getRequiredParameters().stream()
                .filter(p -> !p.isCollected()).toList();
        // 选择题 (选哪一道工序): 只有真对上某个选项才算回答, 其它 16 字内的话一律当新话 (打断), 不拿来「再问一遍」
        TaskContinuationRule.Action action = active.isAwaitingChoice()
                ? (com.cretas.aims.service.ClarificationChoiceMatcher.matchParameterChoice(input, active.getCandidates()) >= 0
                        ? TaskContinuationRule.Action.ANSWER : TaskContinuationRule.Action.INTERRUPT)
                : TaskContinuationRule.forActive(input, pending, isKnownCommand);
        if (action == TaskContinuationRule.Action.INTERRUPT && isEnabledFor(active.getFactoryId())
                && TaskContinuationRule.resumeTarget(input, List.of(active), phraseIntent, intentNames).isPresent()) {
            return TaskContinuationRule.Action.REPEAT;
        }
        return action;
    }

    /** REPEAT 时回给用户的话: 与恢复时同一句 (回到 X, 已记下…, 还需要…)。不改任何状态。 */
    public static String repeatMessage(ConversationSession active, Function<String, List<String>> intentNames) {
        return resumeMessage(active, intentNames);
    }

    /** 同上, 参数名按 {@code paramLabels} 给人看的名字说 (见 {@link #toolParamLabels})。 */
    public static String repeatMessage(ConversationSession active, Function<String, List<String>> intentNames,
                                       BiFunction<String, String, String> paramLabels) {
        return resumeMessage(active, intentNames, paramLabels);
    }

    /** 恢复任务时使用配置的意图名称。 */
    public static List<String> namesOf(com.cretas.aims.entity.config.AIIntentConfig config) {
        if (config == null) return List.of();
        String name = config.getIntentName();
        return name == null || name.isBlank() ? List.of() : List.of(name);
    }

    /**
     * 被打断: 开关开 → 挂起进栈; 关 → 取消 (旧行为)。
     *
     * <p>会话行带乐观锁版本号 (终审 S3): 传进来的 {@code session} 若已被同一会话的并发请求改过
     * (例如另一请求刚补了参数或已挂起 / 恢复), 保存抛 ObjectOptimisticLockingFailureException,
     * 不会用旧值覆盖。调用方接住后按「这句话当新话识别」处理。
     */
    @Transactional
    public void interrupt(String factoryId, Long userId, ConversationSession session) {
        LocalDateTime now = clock.get();
        if (!isEnabledFor(factoryId) || !session.suspend(now)) {
            session.cancel();
            sessions.save(session);
            return;
        }
        sessions.save(session);
        log.info("[TaskState] 挂起任务: session={}, intent={}", session.getSessionId(), session.getKnownIntentCode());
        List<ConversationSession> stack = stack(factoryId, userId);
        for (int i = MAX_DEPTH; i < stack.size(); i++) {
            ConversationSession dropped = stack.get(i);
            dropped.cancel();
            sessions.save(dropped);
            log.info("[TaskState] 栈满, 丢弃最早的挂起任务: session={}", dropped.getSessionId());
        }
    }

    /** 本人本厂被挂起且没过期的任务, 栈顶在前。过期的顺手转 TIMEOUT。 */
    @Transactional
    public List<ConversationSession> stack(String factoryId, Long userId) {
        if (factoryId == null || userId == null) return List.of();
        LocalDateTime cutoff = clock.get().minus(SUSPENDED_MAX_AGE);
        List<ConversationSession> live = new ArrayList<>();
        for (ConversationSession s : sessions.findSuspendedByFactoryAndUser(factoryId, userId)) {
            // 防御: 查询已按 factory + user 过滤, 这里再核一次, 跨租户行不可能进栈
            if (!factoryId.equals(s.getFactoryId()) || !userId.equals(s.getUserId())) continue;
            LocalDateTime at = s.getSuspendedAt();
            if (at == null || at.isBefore(cutoff)) {
                s.timeout();
                sessions.save(s);
                continue;
            }
            live.add(s);
        }
        live.sort(Comparator.comparing(ConversationSession::getSuspendedAt).reversed());
        return live;
    }

    /**
     * 没有正在问的任务时, 这句话要不要回到被挂起的任务。要 → 那个任务回到 ACTIVE, 返回下一问。
     *
     * @param phraseIntent 已审核短语表 (原话 → 意图码)
     * @param intentName   意图码 → 给人看的名字
     */
    @Transactional
    public Optional<Resumed> tryResume(String factoryId, Long userId, String input,
                                       Function<String, Optional<String>> phraseIntent,
                                       Function<String, List<String>> intentNames) {
        return tryResume(factoryId, userId, input, phraseIntent, intentNames, null);
    }

    /** 同上, 恢复那句话里参数名按 {@code paramLabels} 给人看的名字说。 */
    @Transactional
    public Optional<Resumed> tryResume(String factoryId, Long userId, String input,
                                       Function<String, Optional<String>> phraseIntent,
                                       Function<String, List<String>> intentNames,
                                       BiFunction<String, String, String> paramLabels) {
        if (!isEnabledFor(factoryId)) return Optional.empty();
        Optional<ConversationSession> target = TaskContinuationRule.resumeTarget(input,
                peek(factoryId, userId), phraseIntent, intentNames);
        if (target.isEmpty()) return Optional.empty();
        var denied = writeConversationAdmission.byIntent(factoryId, userId, target.get().getKnownIntentCode());
        if (denied.isPresent()) return Optional.of(new Resumed(target.get(), denied.get(), true));
        return stack(factoryId, userId).stream()
                .filter(s -> s.getSessionId().equals(target.get().getSessionId())).findFirst()
                .flatMap(session -> resume(session, intentNames, paramLabels));
    }

    /** 识别和写入准入通过后，恢复栈中最近挂起的同码任务。 */
    @Transactional
    public Optional<Resumed> tryResumeSelectedTask(String factoryId, Long userId, String intentCode,
                                                   String input, boolean hasNewParameters,
                                                   Function<String, List<String>> intentNames,
                                                   BiFunction<String, String, String> paramLabels) {
        if (!isEnabledFor(factoryId) || intentCode == null || hasNewParameters
                || input == null || input.isBlank() || TaskContinuationRule.containsValue(input)) {
            return Optional.empty();
        }
        Optional<ConversationSession> target = peek(factoryId, userId).stream()
                .filter(session -> intentCode.equals(session.getKnownIntentCode())).findFirst();
        if (target.isEmpty()) return Optional.empty();
        var denied = writeConversationAdmission.byIntent(factoryId, userId, target.get().getKnownIntentCode());
        if (denied.isPresent()) return Optional.of(new Resumed(target.get(), denied.get(), true));
        return stack(factoryId, userId).stream()
                .filter(session -> session.getSessionId().equals(target.get().getSessionId()))
                .findFirst()
                .flatMap(session -> resume(session, intentNames, paramLabels));
    }

    private List<ConversationSession> peek(String factoryId, Long userId) {
        if (factoryId == null || userId == null) return List.of();
        return sessions.findSuspendedByFactoryAndUser(factoryId, userId).stream()
                .filter(s -> factoryId.equals(s.getFactoryId()) && userId.equals(s.getUserId()))
                .sorted(Comparator.comparing(ConversationSession::getSuspendedAt,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
    }

    private Optional<Resumed> resume(ConversationSession session, Function<String, List<String>> intentNames,
                                     BiFunction<String, String, String> paramLabels) {
        LocalDateTime now = clock.get();
        // 同一时刻只留一个在问的任务 (与 startParameterCollection 同口径); 挂起的不受影响
        sessions.cancelActiveSessionsForUser(session.getFactoryId(), session.getUserId(), now);
        if (!session.resumeFromSuspension(now)) return Optional.empty();
        String message = resumeMessage(session, intentNames, paramLabels);
        session.addAssistantMessage(message);
        sessions.save(session);
        log.info("[TaskState] 恢复任务: session={}, intent={}", session.getSessionId(), session.getKnownIntentCode());
        return Optional.of(new Resumed(session, message));
    }

    /**
     * 给识别层的脱敏摘要 (白名单见 {@link TaskStateSummary})。开关关、身份不明或没有任务 → 空 map。
     *
     * @param sessionId 请求带的会话 id (可空): 用来找正在问的任务和最近一次只读查询
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Map<String, Object> summary(String factoryId, Long userId, String sessionId) {
        if (!isEnabledFor(factoryId) || factoryId == null || userId == null) return Map.of();
        boolean withholdNumbers = true;
        try {
            withholdNumbers = secrecy == null || secrecy.isOn(factoryId, SecrecyItem.PROCESS_SECRET);
        } catch (RuntimeException e) {
            logSummaryFailure(e);
        }
        try {
            ConversationTaskStateService target = transactionalSelf == null ? this : transactionalSelf;
            return target.summaryInTransaction(factoryId, userId, sessionId, withholdNumbers);
        } catch (RuntimeException e) {
            logSummaryFailure(e);
            return Map.of();
        }
    }

    private void logSummaryFailure(RuntimeException e) {
        Throwable inner = e;
        while (inner.getCause() != null && inner.getCause() != inner) inner = inner.getCause();
        String stack = Arrays.stream(inner.getStackTrace()).limit(30)
                .map(frame -> frame.getClassName() + "." + frame.getMethodName() + ":" + frame.getLineNumber())
                .collect(Collectors.joining(" <- "));
        log.warn("[TaskState] 摘要生成失败, type={}, stack={}", inner.getClass().getName(), stack);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> summaryInTransaction(String factoryId, Long userId, String sessionId,
                                                     boolean withholdNumbers) {
            TaskStateSummary.Current current = null;
            if (sessionId != null && !sessionId.isBlank()) {
                Optional<ConversationSession> active = sessions
                        .findBySessionIdAndFactoryIdAndUserId(sessionId, factoryId, userId)
                        .filter(ConversationSession::isParameterCollectionMode)
                        .filter(s -> s.getStatus() == SessionStatus.ACTIVE && !s.isExpired());
                if (active.isPresent()) {
                    current = new TaskStateSummary.Current(active.get().getKnownIntentCode(),
                            active.get().getCollectedParameters());
                } else if (conversationMemoryService != null) {
                    ConversationContext context = conversationMemoryService.getContext(sessionId);
                    Optional<ReadTurnParameters.Snapshot> read =
                            ReadTurnParameters.latest(context, factoryId, userId, clock.get());
                    if (read.isPresent()) {
                        current = new TaskStateSummary.Current(read.get().intentCode(), read.get().params());
                    }
                }
            }
            LocalDateTime cutoff = clock.get().minus(SUSPENDED_MAX_AGE);
            List<ConversationSession> live = peek(factoryId, userId).stream()
                    .filter(s -> s.getSuspendedAt() != null && !s.getSuspendedAt().isBefore(cutoff))
                    .toList();
            return TaskStateSummary.build(current, live, withholdNumbers);
    }

    static String resumeMessage(ConversationSession session, Function<String, List<String>> intentNames) {
        return resumeMessage(session, intentNames, null);
    }

    /**
     * 恢复 / 重问时对用户说的话。参数一律用给人看的名字 (F006 实测缺陷 2: 以前会写成「已记下 actualQuantity：100」):
     * 会话里存的标签 → 工具参数说明 ({@code paramLabels}) → 常用参数表, 取第一个不是字段名的, 截掉括号/逗号后的补充说明。
     * 三处都只有字段名的参数不列名字, 只说「另有 N 项已记下」—— 回复里永远不出现驼峰字段名。
     *
     * @param paramLabels (意图码, 参数名) → 工具参数说明, 可空
     */
    static String resumeMessage(ConversationSession session, Function<String, List<String>> intentNames,
                                BiFunction<String, String, String> paramLabels) {
        String code = session.getKnownIntentCode();
        String name = null;
        try {
            List<String> names = intentNames == null ? null : intentNames.apply(code);
            name = names == null || names.isEmpty() ? null : names.get(0);
        } catch (RuntimeException ignored) {
            // 名字只是给人看的, 拿不到就用意图码
        }
        StringBuilder sb = new StringBuilder("好的，回到刚才的「").append(name == null || name.isBlank() ? code : name)
                .append("」。");
        List<String> filled = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        int unnamedFilled = 0;
        int unnamedMissing = 0;
        java.util.Set<String> required = new java.util.HashSet<>();
        session.getRequiredParameters().forEach(p -> required.add(p.getName()));
        for (Map.Entry<String, String> e : session.getCollectedParameters().entrySet()) {
            if (required.contains(e.getKey())) continue;
            String label = displayLabel(code, e.getKey(), null, paramLabels);
            if (label == null) unnamedFilled++;
            else filled.add(label + "：" + e.getValue());
        }
        for (RequiredParameter p : session.getRequiredParameters()) {
            String label = displayLabel(code, p.getName(), p.getLabel(), paramLabels);
            if (p.isCollected()) {
                if (label == null) unnamedFilled++;
                else filled.add(label + "：" + p.getValue());
            } else if (label == null) {
                unnamedMissing++;
            } else {
                missing.add(label);
            }
        }
        if (unnamedFilled > 0) filled.add((filled.isEmpty() ? "" : "另有 ") + unnamedFilled + " 项信息");
        if (unnamedMissing > 0) missing.add((missing.isEmpty() ? "" : "另 ") + unnamedMissing + " 项信息");
        if (!filled.isEmpty()) sb.append("已记下 ").append(String.join("，", filled)).append("。");
        if (!missing.isEmpty()) sb.append("还需要：").append(String.join("、", missing)).append("。");
        if (session.isAwaitingChoice()) {
            // 选择题: 恢复时把选项重新列出来 (回「1」才对得上), 不说内部编号
            List<ConversationSession.CandidateIntent> options = session.getCandidates();
            sb.append("\n");
            for (int i = 0; i < options.size(); i++) {
                sb.append(i + 1).append(". ").append(options.get(i).getIntentName()).append("\n");
            }
            sb.append("回前面的数字，或者直接说产品名、工序名。\n");
        }
        sb.append("填好后会先给您确认，不会直接提交。");
        return sb.toString();
    }

    /** 字段名长相 (actualQuantity / task_id): 只要是 ASCII 标识符就不给用户看。 */
    private static final java.util.regex.Pattern FIELD_NAME = java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /** 工具没写说明时的兜底 (与 AbstractBusinessTool#getParameterDisplayName 同口径的人话)。 */
    private static final Map<String, String> COMMON_LABELS = Map.ofEntries(
            Map.entry("actualQuantity", "实际产量"),
            Map.entry("taskId", "工序任务"),
            Map.entry("quantity", "数量"),
            Map.entry("batchId", "批次号"),
            Map.entry("batchNumber", "批次号"),
            Map.entry("materialTypeId", "原材料"),
            Map.entry("productionPlanId", "生产计划"),
            Map.entry("supplierId", "供应商"),
            Map.entry("reason", "原因"),
            Map.entry("notes", "备注"),
            Map.entry("status", "状态"));

    /** 给人看的参数名; 三个来源都只有字段名时返回 null (调用方只计数, 不列名字)。 */
    static String displayLabel(String intentCode, String name, String storedLabel,
                               BiFunction<String, String, String> paramLabels) {
        String fromTool = null;
        if (paramLabels != null && name != null) {
            try {
                fromTool = paramLabels.apply(intentCode, name);
            } catch (RuntimeException ignored) {
                // 说明只是给人看的, 拿不到就看下一个来源
            }
        }
        for (String candidate : new String[]{storedLabel, fromTool, name == null ? null : COMMON_LABELS.get(name)}) {
            String shortened = shortLabel(candidate);
            if (shortened != null) return shortened;
        }
        return null;
    }

    /** 「实际产量（一个数字，单位按…）」→「实际产量」; 空或字段名 → null。 */
    static String shortLabel(String raw) {
        if (raw == null) return null;
        String s = raw.strip();
        int cut = s.length();
        for (char c : new char[]{'（', '(', '，', ',', '。', '；', ';', '：', ':', ' '}) {
            int i = s.indexOf(c);
            if (i >= 0 && i < cut) cut = i;
        }
        s = s.substring(0, cut).strip();
        if (s.isEmpty() || FIELD_NAME.matcher(s).matches()) return null;
        return s;
    }

    /**
     * (意图码, 参数名) → 绑定工具的参数说明 (工具 schema 的 description)。两个入口共用, 拿不到返回 null。
     */
    public static BiFunction<String, String, String> toolParamLabels(
            Function<String, Optional<com.cretas.aims.entity.config.AIIntentConfig>> intentByCode,
            com.cretas.aims.ai.tool.ToolRegistry toolRegistry) {
        return (intentCode, param) -> {
            if (intentByCode == null || toolRegistry == null || intentCode == null || param == null) return null;
            String toolName = intentByCode.apply(intentCode)
                    .map(com.cretas.aims.entity.config.AIIntentConfig::getToolName).orElse(null);
            if (toolName == null || toolName.isBlank()) return null;
            return toolRegistry.getExecutor(toolName).map(tool -> {
                Map<String, Object> schema = tool.getParametersSchema();
                if (schema == null || !(schema.get("properties") instanceof Map<?, ?> props)) return null;
                return props.get(param) instanceof Map<?, ?> def && def.get("description") instanceof String d
                        ? d : null;
            }).orElse(null);
        };
    }
}

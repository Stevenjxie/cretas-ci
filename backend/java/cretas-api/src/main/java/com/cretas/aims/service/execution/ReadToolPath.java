package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.PythonLLMClient;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ChatMessage;
import com.cretas.aims.ai.dto.Tool;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.gateway.readperm.ToolReadPermissionGate;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.consent.LlmEgressGuard;
import com.cretas.aims.service.consent.LlmEgressRedactor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 读工具新路径 (ARCH-LLM-TOOLS-P2 首批): 「大模型 + 工具调用」选工具并经工具参数填筛选条件。
 *
 * <p>本类只做「选」: 给模型看调用者有权限的清单内读工具 ({@link ReadToolPathCatalog}, 首批 + 第二批), 校验模型的选择。
 * 「执行」不在这里 —— 选中后由流式管线按绑定意图走原有的统一执行入口
 * ({@code executeAndStreamResult → ToolDispatchService.executeWithTool → ToolInvocationEntry}),
 * 意图权限、RBAC、读权限闸、价格 / 工艺保密、审计全部照旧。
 *
 * <p>失败即关: 开关关、模型出错 / 超时、没选工具、选了转交、选了清单外的工具、参数不合 schema、
 * 参数值在用户原话里找不到 —— 一律 {@link Decision#fallback}, 调用方原样走旧意图管线。本类从不自己回答、不追问、不报错。
 *
 * <p>⛔ 模型之前没有句子 / 关键词 / 正则规则: 一句话是不是首批读查询、是不是写操作, 都由模型在工具清单里决定
 * (写操作与清单外的问题调用 {@link #HAND_OFF})。模型之后的校验只看结构 (工具名、schema、取值出处)。
 */
@Component
public class ReadToolPath {
    private static final Logger log = LoggerFactory.getLogger(ReadToolPath.class);

    /** 模型用它表示「这句话不归首批读工具」: 写操作、清单外的问题、条件填不进参数、拿不准。 */
    static final String HAND_OFF = "not_a_listed_query";
    static final String EGRESS_SITE = "read-tool-path";
    static final String CALLER = "llm.read_tool_path";
    static final String AUDIT_EVENT = "AI_READ_TOOL_PATH";
    static final int MAX_HISTORY_TURNS = 3;
    /** 身份 / 租户类参数名 (比较前转小写并去掉下划线): 只能来自登录态, 模型填了一律不认, 也不给模型看。 */
    private static final Set<String> IDENTITY_KEYS = Set.of("factoryid", "tenantid", "userid", "username",
            "userrole", "role", "rolecode", "operatorid", "actorid", "departmentid");
    private static final ZoneId FACTORY_ZONE = ZoneId.of("Asia/Shanghai");

    /** 回落原因 (审计日志的 reason 字段; 固定事件名, 不按中文文案 grep)。 */
    public enum Reason {
        SWITCH_OFF, NO_ACTOR, NO_VISIBLE_TOOL, EGRESS_REDACTED, MODEL_ERROR, MODEL_TIMEOUT, NO_TOOL_CALL,
        MULTIPLE_TOOL_CALLS, HANDED_OFF, TOOL_NOT_OFFERED, BAD_ARGUMENTS, UNKNOWN_ARGUMENT, BAD_ENUM, BAD_DATE,
        MISSING_REQUIRED, UNGROUNDED_ARGUMENT, OUTSIDE_TOOL_SCOPE
    }

    /** 选择结果。selected=false 时 tool / intent / arguments 为空, 调用方走旧意图管线。 */
    public record Decision(boolean selected, Reason reason, ToolExecutor tool, AIIntentConfig intent,
                           Map<String, Object> arguments) {
        static Decision fallback(Reason reason) {
            return new Decision(false, reason, null, null, Map.of());
        }

        static Decision selected(ToolExecutor tool, AIIntentConfig intent, Map<String, Object> arguments) {
            return new Decision(true, null, tool, intent, Map.copyOf(arguments));
        }
    }

    private record Offered(ToolExecutor tool, AIIntentConfig intent) {
    }

    private final ReadToolPathSwitch pathSwitch;
    private final ToolRegistry toolRegistry;
    private final ToolReadPermissionGate readPermissionGate;
    private final ToolRbacEnforcer rbacEnforcer;
    private final WriteGuardService writeGuard;
    private final IntentPermissionGate intentPermissionGate;
    private final AIIntentService intents;
    private final PythonLLMClient llm;
    private final LlmEgressGuard egressGuard;
    private final ObjectMapper mapper;
    private Clock clock = Clock.system(FACTORY_ZONE);
    private final ExecutorService modelPool = new ThreadPoolExecutor(2, 8, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), r -> {
                Thread t = new Thread(r, "read-tool-path-model");
                t.setDaemon(true);
                return t;
            }, new ThreadPoolExecutor.AbortPolicy());

    @Autowired
    public ReadToolPath(ReadToolPathSwitch pathSwitch, @Lazy ToolRegistry toolRegistry,
                        @Lazy ToolReadPermissionGate readPermissionGate, @Lazy ToolRbacEnforcer rbacEnforcer,
                        @Lazy WriteGuardService writeGuard, @Lazy IntentPermissionGate intentPermissionGate,
                        @Lazy AIIntentService intents, @Lazy PythonLLMClient llm, LlmEgressGuard egressGuard,
                        ObjectMapper mapper) {
        this.pathSwitch = pathSwitch;
        this.toolRegistry = toolRegistry;
        this.readPermissionGate = readPermissionGate;
        this.rbacEnforcer = rbacEnforcer;
        this.writeGuard = writeGuard;
        this.intentPermissionGate = intentPermissionGate;
        this.intents = intents;
        this.llm = llm;
        this.egressGuard = egressGuard;
        this.mapper = mapper;
    }

    void setClock(Clock clock) {
        this.clock = clock;
    }

    /** 开关 (工厂 × 入口)。关 = 调用方完全不碰本类其它方法, 行为与没有新路径时相同。 */
    public boolean enabled(String factoryId, String entry) {
        return pathSwitch.enabled(factoryId, entry);
    }

    /**
     * 让模型在调用者可见的首批读工具里选一个并填参数。任何不确定都回落。
     *
     * @param history 识别用最近对话 ({@code role} / {@code content}); 只取最近几条用户的话作上下文
     */
    public Decision decide(String factoryId, Long userId, String userRole, String entry, String userInput,
                           List<Map<String, String>> history) {
        long started = System.currentTimeMillis();
        if (!enabled(factoryId, entry)) {
            return Decision.fallback(Reason.SWITCH_OFF);
        }
        int queryLen = userInput == null ? 0 : userInput.length();
        if (factoryId == null || userId == null || userInput == null || userInput.isBlank()) {
            return audited(Decision.fallback(Reason.NO_ACTOR), factoryId, entry, userRole, 0, null, queryLen, started);
        }
        List<Offered> offered = visibleTools(factoryId, userId, userRole);
        if (offered.isEmpty()) {
            return audited(Decision.fallback(Reason.NO_VISIBLE_TOOL), factoryId, entry, userRole, 0, null,
                    queryLen, started);
        }
        List<String> previous = previousUserTurns(history);
        List<String> outgoing = new ArrayList<>(previous);
        outgoing.add(userInput);
        LlmEgressRedactor.Result redacted = egressGuard.texts(EGRESS_SITE, factoryId, outgoing.toArray(String[]::new));
        if (redacted.refused() || !redacted.texts().equals(outgoing)) {
            // 原话里有要脱敏的内容 (保密产品名等): 代号进了工具参数就对不上本厂数据, 这一轮不走新路径。
            return audited(Decision.fallback(Reason.EGRESS_REDACTED), factoryId, entry, userRole, offered.size(),
                    null, queryLen, started);
        }
        ChatCompletionResponse response;
        try {
            response = callModel(offered, previous, userInput);
        } catch (TimeoutException timeout) {
            return audited(Decision.fallback(Reason.MODEL_TIMEOUT), factoryId, entry, userRole, offered.size(),
                    null, queryLen, started);
        } catch (Exception failure) {
            log.warn("read tool path model call failed: {}", failure.getClass().getSimpleName());
            return audited(Decision.fallback(Reason.MODEL_ERROR), factoryId, entry, userRole, offered.size(),
                    null, queryLen, started);
        }
        String model = response == null ? null : response.getModel();
        Decision decision = validate(response, offered, userInput, previous);
        return audited(decision, factoryId, entry, userRole, offered.size(), model, queryLen, started);
    }

    /**
     * 执行前的二次拦截 (不看读权限闸的 shadow / enforce 模式): 选中到执行之间权限变了, 或有人绕过可见性直接构造了选择,
     * 这里拒绝。返回非空 = 拒绝原因 (固定事件名, 不给用户看)。
     */
    public Optional<String> denyBeforeExecute(ToolExecutor tool, String factoryId, Long userId, String userRole,
                                              String entry) {
        Optional<String> denied;
        try {
            denied = tool == null || !ReadToolPathCatalog.contains(tool.getToolName())
                    ? Optional.of("NOT_IN_FIRST_BATCH")
                    : invisibleReason(tool, TrustedExecutionContext.principal(factoryId, userId, userRole));
        } catch (RuntimeException unavailable) {
            denied = Optional.of("CHECK_UNAVAILABLE");
        }
        if (denied.isPresent()) {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("factoryId", factoryId);
            line.put("entry", entry);
            line.put("role", userRole);
            line.put("outcome", "denied_before_execute");
            line.put("reason", denied.get());
            line.put("tool", tool == null ? null : tool.getToolName());
            try {
                log.warn("{} {}", AUDIT_EVENT, mapper.writeValueAsString(line));
            } catch (Exception unserializable) {
                log.warn("{} denied_before_execute", AUDIT_EVENT);
            }
        }
        return denied;
    }

    /** 调用者可见的首批读工具: 清单内、已注册、只读、已声明读权限且本人满足、中央 RBAC 放行、绑定意图在用且意图权限不拒。 */
    List<Offered> visibleTools(String factoryId, Long userId, String userRole) {
        Map<String, Object> principal = TrustedExecutionContext.principal(factoryId, userId, userRole);
        List<Offered> visible = new ArrayList<>();
        for (Map.Entry<String, String> entry : ReadToolPathCatalog.OFFERED.entrySet()) {
            try {
                ToolExecutor tool = toolRegistry.getExecutor(entry.getKey()).orElse(null);
                if (tool == null || invisibleReason(tool, principal).isPresent()) {
                    continue;
                }
                AIIntentConfig intent = intents.getIntentByCode(factoryId, entry.getValue()).orElse(null);
                if (intent == null || !entry.getKey().equals(intent.getToolName())
                        || intentPermissionGate.check(intent, userId, userRole).isDenied()) {
                    continue;
                }
                visible.add(new Offered(tool, intent));
            } catch (RuntimeException unavailable) {
                // 判不出来 = 不给看 (fail closed)
                log.warn("read tool path visibility check failed for {}: {}", entry.getKey(),
                        unavailable.getClass().getSimpleName());
            }
        }
        return visible;
    }

    private Optional<String> invisibleReason(ToolExecutor tool, Map<String, Object> principal) {
        if (tool.getAccessMode() != ToolExecutor.AccessMode.READ || writeGuard.isWriteTool(tool)) {
            return Optional.of("NOT_READ_TOOL");
        }
        Optional<ToolReadPermissionGate.DenyReason> denied = readPermissionGate.denyReason(tool, principal);
        if (denied.isPresent()) {
            return Optional.of(denied.get().name());
        }
        if (!rbacEnforcer.isAllowed(tool, principal)) {
            return Optional.of("RBAC_DENIED");
        }
        return Optional.empty();
    }

    private static List<String> previousUserTurns(List<Map<String, String>> history) {
        List<String> turns = new ArrayList<>();
        if (history != null) {
            for (Map<String, String> turn : history) {
                if (turn != null && "user".equals(turn.get("role")) && turn.get("content") != null
                        && !turn.get("content").isBlank()) {
                    turns.add(turn.get("content"));
                }
            }
        }
        return turns.size() <= MAX_HISTORY_TURNS ? turns : turns.subList(turns.size() - MAX_HISTORY_TURNS, turns.size());
    }

    private ChatCompletionResponse callModel(List<Offered> offered, List<String> previous, String userInput)
            throws Exception {
        List<Tool> tools = new ArrayList<>();
        for (Offered o : offered) {
            Map<String, Object> schema = o.tool().getParametersSchema();
            // schema 顶层的说明 (例如「仅全厂汇总, 不支持指定原料」) 并进函数说明, 模型才看得到这条限制
            String limits = schema != null && schema.get("description") instanceof String text ? " " + text : "";
            tools.add(Tool.of(o.tool().getToolName(), o.tool().getDescription() + limits,
                    offeredSchema(o.tool().getToolName(), schema)));
        }
        tools.add(Tool.of(HAND_OFF, "这句话不是上面任何一个查询函数能直接回答的: 要新增、修改、删除、审批、报工、入库、出库等"
                + "任何会改动数据的操作; 闲聊或知识问答; 问的数据不在上面的查询函数里; 用户说的条件在该函数里没有对应参数; "
                + "或者你拿不准。", Map.of("type", "object", "properties", Map.of())));
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.system(systemPrompt()));
        StringBuilder user = new StringBuilder();
        if (!previous.isEmpty()) {
            user.append("用户此前说过 (仅供理解这一句指什么):\n");
            previous.forEach(line -> user.append("- ").append(line).append('\n'));
            user.append("用户这一句:\n");
        }
        user.append(userInput);
        messages.add(ChatMessage.user(user.toString()));
        String slot = pathSwitch.slot();
        FutureTask<ChatCompletionResponse> call = new FutureTask<>(
                () -> llm.chatCompletionWithTools(messages, tools, "auto", slot, CALLER));
        try {
            // 本轮的 AI 能力等级 / 轮次票据是请求线程上的上下文, 带到模型线程上 (调用结束后还原)
            modelPool.execute(com.cretas.aims.client.AiLevelRequest.capture(true, call));
        } catch (RejectedExecutionException busy) {
            throw new IllegalStateException("read tool path model pool is full");
        }
        try {
            return call.get(pathSwitch.timeoutMs(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            call.cancel(true);
            throw timeout;
        }
    }

    private String systemPrompt() {
        LocalDate today = LocalDate.now(clock.withZone(FACTORY_ZONE));
        return "你是工厂业务系统的只读查询路由。你不直接回答用户, 只能调用一个函数。\n"
                + "1. 用户要查的数据正好由某个查询函数提供时, 调用那一个函数。\n"
                + "2. 参数只填用户明确说出的条件, 名称、编号照用户的原字填写; 用户没说的条件不要填, 不要猜。\n"
                + "3. 日期按今天换算成 yyyy-MM-dd; 函数有周期枚举且用户说的是那个周期时, 优先用枚举。\n"
                + "4. 其余情况一律调用 " + HAND_OFF + " (见该函数说明), 不要勉强选查询函数。\n"
                + "今天是 " + today + " (" + today.getDayOfWeek() + ")。";
    }

    /** 给模型看的 schema: 去掉 x- 扩展键和分页参数 (页码 / 每页条数由程序按原话或服务端翻页绑定)。 */
    static Map<String, Object> modelSchema(Map<String, Object> schema) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", "object");
        Map<String, Object> properties = new LinkedHashMap<>();
        ReadTurnParameters.properties(schema).forEach((key, value) -> {
            if (key instanceof String name && !ReadTurnParameters.isPagingKey(name) && !isIdentityKey(name)) {
                properties.put(name, value);
            }
        });
        out.put("properties", properties);
        List<String> required = required(schema);
        if (!required.isEmpty()) {
            out.put("required", required);
        }
        return out;
    }

    /** {@link #modelSchema} 加上该工具的判别参数 (只在选工具时给模型看, 见 {@link ReadToolPathCatalog.Discriminator})。 */
    @SuppressWarnings("unchecked")
    static Map<String, Object> offeredSchema(String toolName, Map<String, Object> schema) {
        Map<String, Object> out = modelSchema(schema);
        // The dispatcher's unsupportedPeriods check consumes this before execution.
        // CONDITION_CHECKED already receives the field in its mandatory second pass.
        if (!ReadToolPathCatalog.CONDITION_CHECKED.contains(toolName)) {
            ((Map<String, Object>) out.get("properties")).putIfAbsent("week", ToolDispatchService.WEEK_FILTER);
        }
        ReadToolPathCatalog.Discriminator discriminator = ReadToolPathCatalog.DISCRIMINATORS.get(toolName);
        if (discriminator == null) {
            return out;
        }
        ((Map<String, Object>) out.get("properties")).put(discriminator.name(), discriminator.definition());
        if (discriminator.required()) {
            List<String> required = new ArrayList<>(required(out));
            required.add(discriminator.name());
            out.put("required", required);
        }
        return out;
    }

    private static List<String> required(Map<String, Object> schema) {
        List<String> required = new ArrayList<>();
        if (schema != null && schema.get("required") instanceof List<?> list) {
            list.forEach(item -> {
                if (item instanceof String name) required.add(name);
            });
        }
        return required;
    }

    private Decision validate(ChatCompletionResponse response, List<Offered> offered, String userInput,
                              List<String> previous) {
        if (response == null || response.hasError() || response.getChoices() == null
                || response.getChoices().isEmpty() || response.getChoices().get(0) == null
                || response.getChoices().get(0).getMessage() == null) {
            return Decision.fallback(Reason.MODEL_ERROR);
        }
        List<ToolCall> calls = response.getChoices().get(0).getMessage().getToolCalls();
        if (calls == null || calls.isEmpty()) {
            return Decision.fallback(Reason.NO_TOOL_CALL);
        }
        if (calls.size() != 1 || calls.get(0) == null || calls.get(0).getFunction() == null) {
            return Decision.fallback(Reason.MULTIPLE_TOOL_CALLS);
        }
        String name = calls.get(0).getFunction().getName();
        if (HAND_OFF.equals(name)) {
            return Decision.fallback(Reason.HANDED_OFF);
        }
        Offered chosen = offered.stream().filter(o -> o.tool().getToolName().equals(name)).findFirst().orElse(null);
        if (chosen == null) {
            return Decision.fallback(Reason.TOOL_NOT_OFFERED);
        }
        JsonNode raw;
        try {
            String json = calls.get(0).getFunction().getArguments();
            raw = mapper.readTree(json == null || json.isBlank() ? "{}" : json);
        } catch (Exception unparseable) {
            return Decision.fallback(Reason.BAD_ARGUMENTS);
        }
        if (raw == null || !raw.isObject()) {
            return Decision.fallback(Reason.BAD_ARGUMENTS);
        }
        Map<String, Object> schema = chosen.tool().getParametersSchema();
        Map<?, ?> properties = ReadTurnParameters.properties(schema);
        String said = (String.join("\n", previous) + "\n" + userInput).toLowerCase(Locale.ROOT);
        Map<String, Object> arguments = new LinkedHashMap<>();
        ReadToolPathCatalog.Discriminator discriminator = ReadToolPathCatalog.DISCRIMINATORS.get(name);
        boolean discriminated = false;
        Iterator<Map.Entry<String, JsonNode>> fields = raw.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            String key = field.getKey();
            JsonNode value = field.getValue();
            if (value == null || value.isNull() || (value.isTextual() && value.asText().isBlank())) {
                continue;
            }
            if (discriminator != null && discriminator.name().equals(key)) {
                // 判别参数: 只按枚举值走。取值不在本工具能答的范围 = 这句话不归本工具, 回落 (不拿本工具的数冒充)。
                if (!value.isTextual() || !discriminator.values().contains(value.asText())) {
                    return Decision.fallback(Reason.BAD_ENUM);
                }
                if (!discriminator.executable().contains(value.asText())) {
                    return Decision.fallback(Reason.OUTSIDE_TOOL_SCOPE);
                }
                if (discriminator.carried()) {
                    arguments.put(key, value.asText());
                }
                discriminated = true;
                continue;
            }
            if ("week".equals(key) && !properties.containsKey(key) && value.isTextual()) {
                arguments.put(key, value.asText().trim());
                continue;
            }
            if (!properties.containsKey(key) || isIdentityKey(key)) {
                return Decision.fallback(Reason.UNKNOWN_ARGUMENT);
            }
            if (ReadTurnParameters.isPagingKey(key)) {
                continue;
            }
            if (!value.isValueNode()) {
                return Decision.fallback(Reason.BAD_ARGUMENTS);
            }
            Map<?, ?> definition = properties.get(key) instanceof Map<?, ?> d ? d : Map.of();
            if (definition.get("enum") instanceof List<?> allowed) {
                if (allowed.stream().noneMatch(option -> String.valueOf(option).equals(value.asText()))) {
                    return Decision.fallback(Reason.BAD_ENUM);
                }
            } else if (isDate(key, definition)) {
                if (!value.isTextual() || !parsesAsDate(value.asText())) {
                    return Decision.fallback(Reason.BAD_DATE);
                }
            } else if (value.isTextual() && !saidAsWholeToken(said, value.asText().trim().toLowerCase(Locale.ROOT))) {
                // 名称 / 编号这类自由文本必须是用户说过的原字: 模型自己补的值不进查询
                return Decision.fallback(Reason.UNGROUNDED_ARGUMENT);
            }
            arguments.put(key, value.isTextual() ? value.asText().trim()
                    : value.isBoolean() ? (Object) value.asBoolean()
                    : value.isIntegralNumber() ? (Object) value.asLong() : (Object) value.asDouble());
        }
        if (discriminator != null && discriminator.required() && !discriminated) {
            return Decision.fallback(Reason.MISSING_REQUIRED);
        }
        for (String name0 : required(schema)) {
            if (!arguments.containsKey(name0)) {
                return Decision.fallback(Reason.MISSING_REQUIRED);
            }
        }
        return Decision.selected(chosen.tool(), chosen.intent(), arguments);
    }

    static boolean isIdentityKey(String key) {
        return key != null && IDENTITY_KEYS.contains(key.replace("_", "").toLowerCase(Locale.ROOT));
    }

    /**
     * 取值是不是用户说过的原字, 且没有被截短: 取值以字母 / 数字开头或结尾时, 原话里紧挨着的那一侧不能还是字母 / 数字
     * (用户说批次「A12」, 模型填「A1」不算说过; 模糊匹配的编号被截短会多查出别的批次)。
     */
    static boolean saidAsWholeToken(String said, String value) {
        if (value.isEmpty()) {
            return false;
        }
        boolean headAlnum = asciiAlnum(value.charAt(0));
        boolean tailAlnum = asciiAlnum(value.charAt(value.length() - 1));
        for (int at = said.indexOf(value); at >= 0; at = said.indexOf(value, at + 1)) {
            int end = at + value.length();
            boolean cutBefore = headAlnum && at > 0 && asciiAlnum(said.charAt(at - 1));
            boolean cutAfter = tailAlnum && end < said.length() && asciiAlnum(said.charAt(end));
            if (!cutBefore && !cutAfter) {
                return true;
            }
        }
        return false;
    }

    private static boolean asciiAlnum(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    /** 模型填的「放宽范围」取值 (布尔真 / 枚举 ALL): 用户没说全部而模型填了就是查宽了, 记参数名供评测统计。 */
    static List<String> wideningKeys(Map<String, Object> arguments) {
        List<String> keys = new ArrayList<>();
        arguments.forEach((key, value) -> {
            if (Boolean.TRUE.equals(value) || (value instanceof String text && "ALL".equalsIgnoreCase(text))) {
                keys.add(key);
            }
        });
        return keys;
    }

    private static boolean isDate(String key, Map<?, ?> definition) {
        return "date".equals(definition.get("format")) || "date".equals(key)
                || key.endsWith("Date") || key.equals("dateFrom") || key.equals("dateTo");
    }

    private static boolean parsesAsDate(String text) {
        try {
            LocalDate.parse(text.trim());
            return true;
        } catch (DateTimeParseException invalid) {
            return false;
        }
    }

    /** 审计: 一行 JSON, 只记工具名 / 参数名 / 长度 / 耗时, 不记原话与参数取值。 */
    private Decision audited(Decision decision, String factoryId, String entry, String userRole, int offered,
                             String model, int queryLen, long started) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("factoryId", factoryId);
        line.put("entry", entry);
        line.put("role", userRole);
        line.put("outcome", decision.selected() ? "selected" : "fallback");
        line.put("reason", decision.reason() == null ? null : decision.reason().name());
        line.put("tool", decision.tool() == null ? null : decision.tool().getToolName());
        line.put("intent", decision.intent() == null ? null : decision.intent().getIntentCode());
        line.put("argKeys", new ArrayList<>(decision.arguments().keySet()));
        line.put("widening", wideningKeys(decision.arguments()));
        line.put("offeredTools", offered);
        line.put("slot", pathSwitch.slot());
        line.put("model", model);
        line.put("queryLen", queryLen);
        line.put("elapsedMs", System.currentTimeMillis() - started);
        try {
            log.info("{} {}", AUDIT_EVENT, mapper.writeValueAsString(line));
        } catch (Exception unserializable) {
            log.warn("{} unserializable: {}", AUDIT_EVENT, unserializable.getClass().getSimpleName());
        }
        return decision;
    }
}

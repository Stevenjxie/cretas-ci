package com.cretas.aims.ai.tool.gateway;

import com.cretas.aims.ai.audit.AiTurnToolTrace;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.service.execution.ToolPermissionChain;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.BooleanNode;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 统一工具入口 (AI-LLM-TOOLS-P01-1130 ①): 全仓 {@code ToolExecutor#execute} 只在本类出现。
 *
 * <p>以前 7 条路径各自 {@code tool.execute()} 并各自在旁边挂 W0 写确认 / W9 角色鉴权
 * (ToolDispatchService B / DynamicToolSelectionService C / SkillExecutorImpl D / ToolRouterServiceImpl E /
 * LlmIntentFallbackClientImpl F / SopAgentOrchestratorImpl / MCPServerAdapter), 外加受治理的
 * {@link DefaultToolExecutionGateway}。现在它们都改调本类, 固定顺序:
 * <ol>
 *   <li>W0 写确认 (按 {@link WritePolicy});</li>
 *   <li>角色鉴权 ({@link RoleGate}: 规则仍只有 {@link ToolPermissionChain} / {@link ToolRbacEnforcer} 各一份);</li>
 *   <li>剥掉进程内确认标记 (不序列化、不转给工具);</li>
 *   <li>执行 + 登记 {@link AiTurnToolTrace} (拒绝也登记)。</li>
 * </ol>
 *
 * <p>源码闸 {@code ToolInvocationEntrySourceGateTest}: 除本类外 main 源码不得出现对 ToolExecutor 的直接
 * {@code execute(...)}。新增执行路径只能用 {@link #invoke} / {@link #invokeGoverned}。
 *
 * <p>拒绝统一抛 {@link Refused} (是 {@link IllegalStateException}, 消息与各路径原来的完全相同),
 * 调用方按自己原来的方式呈现 (抛出 / 记步骤错误 / 返回卡片)。
 */
public final class ToolInvocationEntry {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ToolInvocationEntry.class);
    private static final ObjectMapper AUDIT_JSON = new ObjectMapper();

    private ToolInvocationEntry() {
    }

    /** 调用来源 (日志/审计用, 不参与判定)。 */
    public enum Site {
        TOOL_DISPATCH_B, AUTO_PLAN_C, SKILL_D, TOOL_CHAIN_E, LLM_FALLBACK_F, SOP_CHAIN, MCP_READ, GOVERNED_GATEWAY
    }

    /** W0 写确认口径。 */
    public enum WritePolicy {
        /** 写工具 (或写意图) 必须带服务端确认标记。 */
        CONFIRM_REQUIRED,
        /** 只允许读工具, 写工具一律拒绝 (MCP)。 */
        READ_ONLY,
        /** 只允许名单内的自动元数据写, 其余写工具一律拒绝 (SOP 自动流程)。 */
        ALLOWLISTED_WRITES_ONLY
    }

    public enum Reason { WRITE_UNCONFIRMED, PERMISSION_DENIED }

    /** 入口拒绝。消息即给用户看的话, 与迁移前各路径的消息一致。 */
    public static final class Refused extends IllegalStateException {
        private final Reason reason;
        private final Site site;

        Refused(Reason reason, Site site, String message) {
            super(message);
            this.reason = reason;
            this.site = site;
        }

        public Reason getReason() {
            return reason;
        }

        public Site getSite() {
            return site;
        }
    }

    /** 角色鉴权。工厂方法只是把已有的那一份规则接进来, 不另写判定。 */
    @FunctionalInterface
    public interface RoleGate {
        Optional<String> denyReason();

        String UNAVAILABLE = "权限校验暂不可用，未执行任何操作。";

        /** 三道角色门 (一线门 + 旧角色串 + RBAC)。chain 缺失 → 拒绝 (fail-closed)。 */
        static RoleGate chain(ToolPermissionChain chain, ToolExecutor tool, String factoryId, String userRole,
                              AIIntentConfig intent, Map<String, Object> trustedContext) {
            return () -> chain == null ? Optional.of(UNAVAILABLE)
                    : chain.denyReason(tool, factoryId, userRole, intent, trustedContext);
        }

        /** 只有中央 RBAC (enforcer 缺失 → 拒绝)。 */
        static RoleGate rbac(ToolRbacEnforcer enforcer, ToolExecutor tool, Map<String, Object> trustedContext) {
            return () -> {
                if (enforcer == null) {
                    return Optional.of(UNAVAILABLE);
                }
                return enforcer.isAllowed(tool, trustedContext) ? Optional.empty()
                        : Optional.of(enforcer.denyMessage(tool, trustedContext));
            };
        }

        /** 与 SITE B 早返回卡片同一个调用 ({@code ToolRbacEnforcer#check}), 执行前复判口径不漂。 */
        static RoleGate rbacDecision(ToolRbacEnforcer enforcer, ToolExecutor tool, Map<String, Object> trustedContext) {
            return () -> {
                if (enforcer == null) {
                    return Optional.of(UNAVAILABLE);
                }
                ToolRbacEnforcer.Decision decision = enforcer.check(tool, trustedContext);
                if (decision == null) {
                    return Optional.of(UNAVAILABLE);
                }
                return decision.isAllowed() ? Optional.empty() : Optional.of(decision.getMessage());
            };
        }

        /**
         * 调用方在解析执行人时已用同一条 {@link ToolPermissionChain} 判过 (需要先拿到执行人才能绑定读权限 / 上下文)。
         * 只用于登记过的路径: MCP_READ、SOP_CHAIN。
         */
        static RoleGate checkedWhileResolvingActor(Site site) {
            if (site != Site.MCP_READ && site != Site.SOP_CHAIN) {
                throw new IllegalArgumentException("checkedWhileResolvingActor is registered only for MCP_READ/SOP_CHAIN");
            }
            return Optional::empty;
        }
    }

    /**
     * ② 读工具权限闸的挂点: Spring 启动时由 {@code readperm.ToolReadPermissionGate} (@Component, @PostConstruct)
     * 安装。beforeRead 返回非空 = 拒绝 (仅 enforce); afterRead 返回给调用方的结果 (shadow 原样, enforce 剔除)。
     */
    public interface ReadPermissionHook {
        default boolean failClosed(Map<String, Object> context) {
            return false;
        }

        Optional<String> beforeRead(Site site, ToolExecutor tool, Map<String, Object> context);

        String afterRead(Site site, ToolExecutor tool, Map<String, Object> context, String result);
    }

    private static volatile ReadPermissionHook readPermissionHook;

    public static synchronized void installReadPermissionHook(ReadPermissionHook hook) {
        readPermissionHook = hook;
    }

    /** 当前挂着的读权限挂点 (null = 没挂)。 */
    public static ReadPermissionHook readPermissionHook() {
        return readPermissionHook;
    }

    /**
     * 只有挂点仍是 {@code hook} 时才卸下 (B668): 上下文关闭时不清掉后来别的上下文装上的挂点。
     *
     * @return true = 卸下了
     */
    public static synchronized boolean uninstallReadPermissionHook(ReadPermissionHook hook) {
        if (hook == null || readPermissionHook != hook) return false;
        readPermissionHook = null;
        return true;
    }

    /** 一次调用的全部输入。用 {@link #of} 起头, 链式补齐闸门参数。 */
    public static final class Invocation {
        private final Site site;
        private final ToolExecutor tool;
        private final ToolCall call;
        private final Map<String, Object> toolContext;
        private WriteGuardService writeGuard;
        private WritePolicy writePolicy = WritePolicy.CONFIRM_REQUIRED;
        private Map<String, Object> confirmationEvidence = Map.of();
        private boolean writeIntent;
        private Set<String> allowlistedWrites = Set.of();
        private RoleGate roleGate;

        private Invocation(Site site, ToolExecutor tool, ToolCall call, Map<String, Object> toolContext) {
            this.site = Objects.requireNonNull(site, "site");
            this.tool = Objects.requireNonNull(tool, "tool");
            this.call = call;
            this.toolContext = toolContext;
        }

        public static Invocation of(Site site, ToolExecutor tool, ToolCall call, Map<String, Object> toolContext) {
            return new Invocation(site, tool, call, toolContext);
        }

        /** W0: 写工具需要 confirmationEvidence 里有服务端确认标记 (null/空 = 未确认)。 */
        public Invocation confirmRequired(WriteGuardService guard, Map<String, Object> confirmationEvidence) {
            this.writeGuard = guard;
            this.writePolicy = WritePolicy.CONFIRM_REQUIRED;
            this.confirmationEvidence = confirmationEvidence == null ? Map.of() : confirmationEvidence;
            return this;
        }

        /** 绑定意图本身是写意图 (Site B 的意图敏感级兜底)。 */
        public Invocation writeIntent(boolean writeIntent) {
            this.writeIntent = writeIntent;
            return this;
        }

        public Invocation readOnly(WriteGuardService guard) {
            this.writeGuard = guard;
            this.writePolicy = WritePolicy.READ_ONLY;
            return this;
        }

        public Invocation allowlistedWritesOnly(WriteGuardService guard, Set<String> allowlistedWrites) {
            this.writeGuard = guard;
            this.writePolicy = WritePolicy.ALLOWLISTED_WRITES_ONLY;
            this.allowlistedWrites = allowlistedWrites == null ? Set.of() : Set.copyOf(allowlistedWrites);
            return this;
        }

        public Invocation role(RoleGate gate) {
            this.roleGate = gate;
            return this;
        }
    }

    /**
     * 过闸并执行。拒绝抛 {@link Refused}; 工具自身异常原样抛出 (调用方的重试/纠错逻辑不变)。
     */
    public static String invoke(Invocation inv) throws Exception {
        return invoke(inv, null);
    }

    /** Cache replaces only tool execution. Admission and output filtering still use this turn's context. */
    public static String replayRead(Invocation inv, String payload) throws Exception {
        return invoke(inv, Objects.requireNonNull(payload));
    }

    private static String invoke(Invocation inv, String cachedPayload) throws Exception {
        String toolName = inv.tool.getToolName();
        Optional<String> writeRefusal = writeRefusal(inv, toolName);
        if (writeRefusal.isPresent()) {
            AiTurnToolTrace.record(toolName, 0L, AiTurnToolTrace.STATUS_REFUSED_WRITE);
            log.info("W0 write-guard ({}): blocked write tool {}", inv.site, toolName);
            throw new Refused(Reason.WRITE_UNCONFIRMED, inv.site, writeRefusal.get());
        }
        Optional<String> denied = inv.roleGate == null ? Optional.of(RoleGate.UNAVAILABLE) : inv.roleGate.denyReason();
        if (denied.isPresent()) {
            AiTurnToolTrace.record(toolName, 0L, AiTurnToolTrace.STATUS_REFUSED_PERMISSION);
            log.warn("W9 AI-RBAC ({}): denied tool={}", inv.site, toolName);
            throw new Refused(Reason.PERMISSION_DENIED, inv.site, denied.get());
        }
        Map<String, Object> context = WriteGuardService.withoutServerConfirmationMarker(inv.toolContext);
        return executeWithReadPermission(inv.site, inv.tool, inv.call, context, cachedPayload);
    }

    /**
     * {@link DefaultToolExecutionGateway} 专用: 那条路径已按描述符做完策略/确认证明/幂等/审批,
     * 这里只登记调用并执行 (不重复 W0/W9, 否则描述符审批过的确认会被旧标记口径误拒)。
     */
    static String invokeGoverned(ToolExecutor tool, ToolCall call, Map<String, Object> context) throws Exception {
        return executeWithReadPermission(Site.GOVERNED_GATEWAY, tool, call, context, null);
    }

    private static String executeWithReadPermission(Site site, ToolExecutor tool, ToolCall call,
                                                    Map<String, Object> context, String cachedPayload) throws Exception {
        ReadPermissionHook hook = readPermissionHook;
        if (hook == null) {
            return execute(site, tool, call, context, null, cachedPayload);
        }
        Optional<String> readDenied;
        try {
            readDenied = hook.beforeRead(site, tool, context);
        } catch (RuntimeException | StackOverflowError ex) {
            logGateError("before", tool, site, ex);
            readDenied = hook.failClosed(context)
                    ? Optional.of("没有读取「" + tool.getToolName() + "」数据的权限，未执行任何操作。") : Optional.empty();
        }
        if (readDenied.isPresent()) {
            AiTurnToolTrace.record(tool.getToolName(), 0L, AiTurnToolTrace.STATUS_REFUSED_PERMISSION);
            throw new Refused(Reason.PERMISSION_DENIED, site, readDenied.get());
        }
        return execute(site, tool, call, context, hook, cachedPayload);
    }

    private static String afterRead(ReadPermissionHook hook, Site site, ToolExecutor tool,
                                    Map<String, Object> context, String result) {
        try {
            return hook.afterRead(site, tool, context, result);
        } catch (RuntimeException | StackOverflowError ex) {
            logGateError("after", tool, site, ex);
            return hook.failClosed(context)
                    ? "{\"success\":false,\"errorCode\":403,\"message\":\"按权限不显示\"}" : result;
        }
    }

    private static void logGateError(String phase, ToolExecutor tool, Site site, Throwable ex) {
        // Exception messages and stack traces can include raw tool output.
        log.error("AI_READ_PERM_GATE_ERROR phase={} tool={} site={} exception={} cause={}",
                phase, tool.getToolName(), site, ex.getClass().getName(),
                ex.getCause() == null ? "-" : ex.getCause().getClass().getName());
    }

    private static Optional<String> writeRefusal(Invocation inv, String toolName) {
        if (inv.writeGuard == null) {
            return Optional.of(RoleGate.UNAVAILABLE);
        }
        boolean write = inv.writeGuard.isWriteTool(inv.tool) || inv.writeIntent;
        if (!write) {
            return Optional.empty();
        }
        return switch (inv.writePolicy) {
            case CONFIRM_REQUIRED -> inv.writeGuard.isConfirmed(inv.confirmationEvidence) ? Optional.empty()
                    : Optional.of("W0 write-guard: tool '" + toolName + "' 需要显式确认后才能执行");
            case READ_ONLY -> Optional.of("MCP Phase 0 only permits READ and ANALYZE tools");
            case ALLOWLISTED_WRITES_ONLY -> inv.allowlistedWrites.contains(toolName) ? Optional.empty()
                    : Optional.of("SOP 自动流程不允许执行此写操作，请改用对应业务页面确认办理");
        };
    }

    private static String execute(Site site, ToolExecutor tool, ToolCall call, Map<String, Object> context,
                                  ReadPermissionHook hook, String cachedPayload) throws Exception {
        String toolName = tool.getToolName();
        long start = System.nanoTime();
        String status = AiTurnToolTrace.STATUS_FAILED;
        try {
            String result = cachedPayload != null ? cachedPayload : tool.execute(call, context);
            if (hook != null) {
                result = afterRead(hook, site, tool, context, result);
            }
            status = auditStatus(result);
            return result;
        } finally {
            // A replay does not execute the tool, but a refusal belongs to this turn.
            if (cachedPayload == null || AiTurnToolTrace.STATUS_REFUSED_PERMISSION.equals(status)) {
                AiTurnToolTrace.record(toolName, (System.nanoTime() - start) / 1_000_000L, status);
            }
        }
    }

    /** Classify the final envelope only. Do not search messages or arbitrary business records. */
    private static String auditStatus(String result) {
        if (AiTurnToolTrace.active() && result != null) {
            try {
                JsonNode body = AUDIT_JSON.readTree(result);
                if (body == null || body.path("needMoreInfo").asBoolean()
                        || "NEED_MORE_INFO".equals(body.path("status").textValue())) {
                    return AiTurnToolTrace.STATUS_OK;
                }
                JsonNode data = body.path("data");
                if (BooleanNode.FALSE.equals(body.get("success"))) {
                    boolean denied = "403".equals(body.path("errorCode").asText())
                            || "FORBIDDEN".equals(body.path("code").textValue())
                            || "FORBIDDEN".equals(body.path("status").textValue())
                            || "FORBIDDEN".equals(data.path("status").textValue());
                    return denied ? AiTurnToolTrace.STATUS_REFUSED_PERMISSION : AiTurnToolTrace.STATUS_FAILED;
                }
                // AbstractBusinessTool wraps direct maps once and buildSimpleResult payloads twice.
                JsonNode payload = data.path("data");
                if (BooleanNode.TRUE.equals(data.get("denied")) || BooleanNode.TRUE.equals(payload.get("denied"))
                        || ("DENIED".equals(payload.path("status").textValue())
                        && "SELF_ONLY".equals(payload.path("reason").textValue()))) {
                    return AiTurnToolTrace.STATUS_REFUSED_PERMISSION;
                }
            } catch (JsonProcessingException ignored) {
                // An unstructured tool response retains its invocation status.
            }
        }
        return AiTurnToolTrace.STATUS_OK;
    }
}

package com.cretas.aims.service.impl;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.smartbi.AiAgentRule;
import com.cretas.aims.event.SopUploadedEvent;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.repository.smartbi.AiAgentRuleRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.SopAgentOrchestrator;
import com.cretas.aims.service.execution.ToolPermissionChain;
import com.cretas.aims.service.execution.TrustedExecutionContext;
import com.cretas.aims.service.workflow.SandboxedSpelEvaluator;
import com.cretas.aims.service.workflow.SandboxedSpelEvaluator.SpelEvaluationFailure;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SOP Agent 编排服务实现
 *
 * <p>负责编排和执行 SOP 相关的 AI Agent 工作流。
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2026-01-21
 */
@Slf4j
@Service
public class SopAgentOrchestratorImpl implements SopAgentOrchestrator {

    @Autowired
    @Lazy
    private AiAgentRuleRepository ruleRepository;

    @Autowired
    @Lazy
    private ToolRegistry toolRegistry;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private SandboxedSpelEvaluator spelEvaluator;

    /**
     * 监听 SOP 上传事件
     */
    @Override
    @EventListener
    @Async
    public void handleSopUpload(SopUploadedEvent event) {
        log.info("收到 SOP 上传事件: {}", event);

        String factoryId = event.getFactoryId();
        if (!isFactoryUploader(event.getUploader(), factoryId)) {
            log.warn("SOP 分析拒绝: 上传者不是目标工厂用户, sopId={}", event.getSopId());
            return;
        }
        Map<String, Object> context = event.toContext();

        try (var locale = RequestLocaleContext.bind(event.getRequestLanguage())) {
            // 查找匹配的规则
            List<AiAgentRule> rules = ruleRepository.findByFactoryIdAndTriggerTypeAndIsActiveTrue(
                    factoryId, AiAgentRule.TRIGGER_SOP_UPLOAD);

            if (rules.isEmpty()) {
                if (!event.isSynchronousDefaultAnalysis()) {
                    log.info("未找到匹配的 SOP_UPLOAD 规则，尝试使用默认流程");
                    executeDefaultSopFlow(event);
                }
                return;
            }

            for (AiAgentRule rule : rules) {
                // 评估条件表达式
                if (!evaluateCondition(rule.getConditionExpression(), context)) {
                    log.debug("规则条件不满足，跳过: ruleId={}, ruleName={}", rule.getId(), rule.getRuleName());
                    continue;
                }

                log.info("执行规则: ruleId={}, ruleName={}", rule.getId(), rule.getRuleName());

                // 执行工具链
                try {
                    Map<String, Object> result = executeToolChainFromConfig(rule.getToolChainConfig(), context, event);
                    log.info("规则执行结束: ruleId={}, success={}", rule.getId(), Boolean.TRUE.equals(result.get("success")));
                    break; // 成功执行一个规则后退出
                } catch (Exception e) {
                    log.error("规则执行失败: ruleId={}, error={}", rule.getId(), e.getClass().getSimpleName());
                    throw e; // 失败时直接抛出异常
                }
            }
        } catch (Exception e) {
            log.error("处理 SOP 上传事件失败: {}", e.getClass().getSimpleName());
        }
    }

    @Override
    public Map<String, Object> executeToolChain(String factoryId, String triggerType, Map<String, Object> context) {
        // 查找匹配的规则
        List<AiAgentRule> rules = ruleRepository.findByFactoryIdAndTriggerTypeAndIsActiveTrue(
                factoryId, triggerType);

        if (rules.isEmpty()) {
            return Map.of("success", false, "message", "未找到匹配的规则");
        }

        for (AiAgentRule rule : rules) {
            if (evaluateCondition(rule.getConditionExpression(), context)) {
                return executeToolChainFromConfig(rule.getToolChainConfig(), context);
            }
        }

        return Map.of("success", false, "message", "没有满足条件的规则");
    }

    @Override
    public Map<String, Object> executeRuleToolChain(String ruleId, Map<String, Object> context) {
        Optional<AiAgentRule> ruleOpt = ruleRepository.findById(ruleId);
        if (ruleOpt.isEmpty()) {
            return Map.of("success", false, "message", "规则不存在: " + ruleId);
        }

        AiAgentRule rule = ruleOpt.get();
        return executeToolChainFromConfig(rule.getToolChainConfig(), context);
    }

    @Override
    public Map<String, Object> analyzeSopAndUpdateComplexity(String factoryId, String fileUrl, String skuCode) {
        Map<String, Object> context = new HashMap<>();
        context.put("factoryId", factoryId);
        context.put("fileUrl", fileUrl);
        context.put("skuCode", skuCode);
        context.put("userId", 0L); // 系统调用
        return analyzeSop(context, null);
    }

    @Override
    public Map<String, Object> analyzeUploadedSop(SopUploadedEvent event) {
        if (!isFactoryUploader(event.getUploader(), event.getFactoryId())) {
            return Map.of("success", false, "error", "SOP 分析仅允许本厂用户执行");
        }
        return analyzeSop(event.toContext(), event);
    }

    private static boolean isFactoryUploader(AuthenticatedActor actor, String factoryId) {
        return actor != null && actor.type() == AuthenticatedActorType.FACTORY_USER
                && factoryId != null && factoryId.equals(actor.factoryId());
    }

    private Map<String, Object> analyzeSop(Map<String, Object> context, SopUploadedEvent upload) {
        // 构建默认工具链配置
        String toolChainConfig = """
            {
                "tools": [
                    {
                        "toolName": "sop_parse_document",
                        "paramsMapping": {"fileUrl": "#{fileUrl}"},
                        "outputKey": "parseResult"
                    },
                    {
                        "toolName": "sop_analyze_complexity",
                        "paramsMapping": {
                            "sopContent": "#{parseResult.data.content}",
                            "steps": "#{parseResult.data.steps}"
                        },
                        "outputKey": "complexityResult"
                    },
                    {
                        "toolName": "sku_update_complexity",
                        "paramsMapping": {
                            "skuCode": "#{skuCode}",
                            "complexity": "#{complexityResult.data.level}",
                            "reason": "#{complexityResult.data.reason}",
                            "stepCount": "#{complexityResult.data.stepCount}",
                            "skillRequired": "#{complexityResult.data.skillRequired}",
                            "qualityCheckCount": "#{complexityResult.data.qualityCheckCount}",
                            "specialEquipment": "#{complexityResult.data.specialEquipment}",
                            "estimatedMinutes": "#{complexityResult.data.estimatedMinutes}"
                        },
                        "outputKey": "updateResult"
                    }
                ]
            }
            """;

        return executeToolChainFromConfig(toolChainConfig, context, upload);
    }

    /**
     * 执行默认 SOP 流程
     */
    private void executeDefaultSopFlow(SopUploadedEvent event) {
        if (event.getSkuCode() == null || event.getSkuCode().isEmpty()) {
            log.info("事件中没有 skuCode，跳过默认流程");
            return;
        }

        Map<String, Object> result = analyzeUploadedSop(event);

        log.info("默认 SOP 流程执行结束: success={}", Boolean.TRUE.equals(result.get("success")));
    }

    /**
     * 评估条件表达式 — Defense-in-depth (B-A7 P0 follow-up to PR #48/#50).
     *
     * <p>Before the fix this method used raw {@link org.springframework.expression.spel.support.StandardEvaluationContext}
     * — that context grants full reflection / Type / static-method / constructor access,
     * so any rule with a malicious {@code conditionExpression} (e.g.
     * {@code T(java.lang.Runtime).getRuntime().exec("...")}) RCE'd on every SOP-upload event.
     * The controller now validates at write time, but data persisted BEFORE the controller
     * fix still needs runtime protection — and untrusted DB content (per zero-trust) should
     * not be evaluated in StandardEvaluationContext anyway.
     *
     * <p>Now delegates to {@link SandboxedSpelEvaluator} which uses
     * {@code SimpleEvaluationContext.forReadOnlyDataBinding()} — sandbox blocks
     * {@code T()}, {@code new}, reflection, assignment, {@code @bean}, {@code #root}.
     */
    private boolean evaluateCondition(String expression, Map<String, Object> context) {
        if (expression == null || expression.trim().isEmpty()) {
            return true; // 无条件则默认满足
        }

        // Mirror previous behaviour: strip wrapping #{...} if present.
        String spelExpression = expression;
        if (spelExpression.startsWith("#{") && spelExpression.endsWith("}")) {
            spelExpression = spelExpression.substring(2, spelExpression.length() - 1);
        }

        try {
            return spelEvaluator.evaluateBoolean(spelExpression, context);
        } catch (SpelEvaluationFailure ex) {
            // Pre-fix DB content with T() / new / reflection — sandbox rejects, do NOT
            // break the event loop. Log + return false so the rule simply doesn't match.
            log.warn("条件表达式评估被沙箱拒绝 (可能含安全风险): expression={}, reason={}",
                    expression, ex.getUserMessage());
            return false;
        } catch (Exception e) {
            log.warn("条件表达式评估失败: expression={}, error={}", expression, e.getMessage());
            return false;
        }
    }

    /**
     * 从配置执行工具链
     */
    private Map<String, Object> executeToolChainFromConfig(String configJson, Map<String, Object> context) {
        return executeToolChainFromConfig(configJson, context, null);
    }

    private Map<String, Object> executeToolChainFromConfig(String configJson, Map<String, Object> context,
                                                            SopUploadedEvent upload) {
        try {
            ToolChainConfig config = objectMapper.readValue(configJson, ToolChainConfig.class);
            return executeToolChainInternal(config, context, upload);
        } catch (Exception e) {
            log.error("解析工具链配置失败: {}", e.getMessage(), e);
            return Map.of("success", false, "error", "工具链配置解析失败: " + e.getMessage());
        }
    }

    /**
     * 执行工具链
     */
    /**
     * S6 (2026-10-29): each SOP chain step goes through the same permission chain as AI chat and Skills,
     * as the authenticated factory user, re-read from the database.
     * No such user, another factory's user, or the chain unavailable → the step is refused.
     */
    @Autowired(required = false)
    private ToolPermissionChain toolPermissionChain;

    @Autowired(required = false)
    private UserRepository userRepository;

    @Autowired
    private PermissionService permissionService;

    @Autowired(required = false)
    private WriteGuardService writeGuardService;

    // SOP upload may persist its derived SKU complexity metadata, after the same
    // user/tenant/permission checks as a read step. This is NOT authorization for
    // configurable chains to perform inventory, finance, or other business writes.
    private static final Set<String> AUTOMATIC_SOP_METADATA_WRITES = Set.of("sku_update_complexity");

    private Optional<String> stepDenied(ToolExecutor executor, Map<String, Object> context, AuthenticatedActor actor,
                                        boolean fromUpload) {
        if (toolPermissionChain == null || userRepository == null || writeGuardService == null) {
            return Optional.of("权限校验暂不可用");
        }
        // Use the central declaration + heuristic classifier, including its
        // fail-closed treatment of missing declarations. Request flags and even
        // another path's confirmation marker cannot authorize a SOP chain write.
        if (writeGuardService.isWriteTool(executor)
                && !AUTOMATIC_SOP_METADATA_WRITES.contains(executor.getToolName())) {
            return Optional.of("SOP 自动流程不允许执行此写操作，请改用对应业务页面确认办理");
        }
        if (!(context.get("factoryId") instanceof String factoryId) || !isFactoryUploader(actor, factoryId)) {
            return Optional.of("没有可确认的执行人");
        }
        Optional<User> user = userRepository.findById(actor.id());
        if (user.isEmpty() || !factoryId.equals(user.get().getFactoryId())
                || !Boolean.TRUE.equals(user.get().getIsActive())) {
            return Optional.of("执行人不存在、已停用或不属于本厂");
        }
        if (fromUpload && !permissionService.hasAnyPermission(user.get(), UPLOAD_PERMISSION)) {
            return Optional.of("执行人已无 SOP 上传权限");
        }
        String currentRole = user.get().getRoleCode();
        TrustedExecutionContext.enforcePrincipal(context, factoryId, actor.id(), currentRole);
        context.put(ToolRbacGuard.SUBJECT_KEY, actor);
        return toolPermissionChain.denyReason(executor, factoryId, currentRole, null, context);
    }

    private Map<String, Object> executeToolChainInternal(ToolChainConfig config, Map<String, Object> context,
                                                         SopUploadedEvent upload) {
        Map<String, Object> outputs = new HashMap<>();
        Map<String, Object> lastResult = null;
        String parseWarning = null;
        AuthenticatedActor actor = upload == null ? AuthenticatedActor.fromCurrentExecution()
                .filter(current -> current.id().equals(context.get("userId"))
                        || (context.get("userId") == null && current.id().equals(context.get("uploadedBy"))))
                .orElse(null) : upload.getUploader();

        for (ToolStep step : config.getTools()) {
            String toolName = step.getToolName();
            log.info("执行工具: toolName={}", toolName);

            // 获取工具执行器
            Optional<ToolExecutor> executorOpt = toolRegistry.getExecutor(toolName);
            if (executorOpt.isEmpty()) {
                log.error("工具不存在: {}", toolName);
                return Map.of("success", false, "error", "工具不存在: " + toolName);
            }

            ToolExecutor executor = executorOpt.get();

            Map<String, Object> stepContext = new HashMap<>(context);
            Optional<String> denied = stepDenied(executor, stepContext, actor, upload != null);
            if (denied.isPresent()) {
                log.warn("SOP 工具链步骤权限拒绝: toolName={}, reason={}", toolName, denied.get());
                return Map.of("success", false, "error", "无权执行「" + toolName + "」: " + denied.get());
            }

            // 解析参数
            Map<String, Object> params = resolveParams(step.getParamsMapping(), context, outputs);

            // 构建 ToolCall
            ToolCall toolCall = buildToolCall(toolName, params);

            try {
                // 执行工具
                if (upload != null && "sop_parse_document".equals(toolName)) {
                    stepContext.put(SopUploadedEvent.class.getName(), upload);
                }
                // 统一工具入口 (AI-LLM-TOOLS-P01 ①): 写口径 = 只放行自动元数据写; 执行人与角色链已在 stepDenied
                // 解析执行人时用同一条 ToolPermissionChain 判过 (要先拿到执行人才能绑定上下文)。
                String resultJson = com.cretas.aims.ai.tool.gateway.ToolInvocationEntry.invoke(
                        com.cretas.aims.ai.tool.gateway.ToolInvocationEntry.Invocation.of(
                                        com.cretas.aims.ai.tool.gateway.ToolInvocationEntry.Site.SOP_CHAIN,
                                        executor, toolCall, stepContext)
                                .allowlistedWritesOnly(writeGuardService, AUTOMATIC_SOP_METADATA_WRITES)
                                .role(com.cretas.aims.ai.tool.gateway.ToolInvocationEntry.RoleGate
                                        .checkedWhileResolvingActor(
                                                com.cretas.aims.ai.tool.gateway.ToolInvocationEntry.Site.SOP_CHAIN)));

                // 解析结果
                Map<String, Object> result = objectMapper.readValue(resultJson,
                        new TypeReference<Map<String, Object>>() {});

                // 保存输出
                if (step.getOutputKey() != null) {
                    outputs.put(step.getOutputKey(), result);
                }

                lastResult = result;

                // 检查是否成功
                if (!Boolean.TRUE.equals(result.get("success"))
                        || (result.get("data") instanceof Map<?, ?> data
                            && Boolean.FALSE.equals(data.get("success")))) {
                    log.warn("工具执行返回失败: toolName={}", toolName);
                    if ("NEED_MORE_INFO".equals(result.get("status"))
                            && result.get("missingParameters") instanceof List<?> missing && !missing.isEmpty()) {
                        return Map.of("success", false, "error", missingStepParameters(toolName, missing),
                                "failedStep", toolName, "lastResult", result);
                    }
                    if (AUTOMATIC_SOP_METADATA_WRITES.contains(toolName)) {
                        // AbstractBusinessTool may have swallowed an exception
                        // after its business service committed. A false wrapper
                        // is not proof of rollback and must never invite replay.
                        return Map.of("success", false, "outcome", "UNKNOWN", "retryable", false,
                                "error", "SOP 写操作结果未确认，请核对实际记录，勿重复执行",
                                "failedStep", toolName, "lastResult", result);
                    }
                    if ("sop_parse_document".equals(toolName)
                            && (Integer.valueOf(422).equals(result.get("errorCode"))
                                || Integer.valueOf(413).equals(result.get("errorCode"))
                                || Integer.valueOf(503).equals(result.get("errorCode")))
                            && result.get("error") instanceof String reason) {
                        return Map.of("success", false, "error", reason,
                                "failedStep", toolName, "lastResult", result);
                    }
                    return Map.of("success", false,
                            "error", "SOP 步骤未完成，请核对实际结果后再继续",
                            "failedStep", toolName, "lastResult", result);
                }

                if ("sop_parse_document".equals(toolName) && result.get("data") instanceof Map<?, ?> parsed
                        && parsed.get("warning") instanceof String warning) {
                    parseWarning = warning;
                    // Keep the parsed pages visible without deriving or persisting SKU metadata from a prefix.
                    break;
                }
                log.info("工具执行完成: toolName={}, outputKey={}", toolName, step.getOutputKey());

            } catch (Exception e) {
                log.error("工具执行异常: toolName={}, error={}", toolName, e.getClass().getSimpleName());
                if (AUTOMATIC_SOP_METADATA_WRITES.contains(toolName)) {
                    return Map.of("success", false, "outcome", "UNKNOWN", "retryable", false,
                            "error", "SOP 写操作执行结果不明，请核对实际记录，勿重复执行",
                            "failedStep", toolName);
                }
                return Map.of(
                        "success", false,
                        "error", "工具执行失败: " + toolName,
                        "failedStep", toolName
                );
            }
        }

        // 返回最后一个工具的结果
        Map<String, Object> finalResult = new HashMap<>();
        finalResult.put("success", true);
        finalResult.put("outputs", outputs);
        if (parseWarning != null) {
            finalResult.put("warning", parseWarning);
        }
        if (lastResult != null) {
            finalResult.put("lastResult", lastResult);
        }

        return finalResult;
    }

    private String missingStepParameters(String toolName, List<?> missing) {
        String step = switch (toolName) {
            case "sop_parse_document" -> ErrorMessages.text("sop.step.parse");
            case "sop_analyze_complexity" -> ErrorMessages.text("sop.step.analyze");
            case "sku_update_complexity" -> ErrorMessages.text("sop.step.update");
            default -> toolName;
        };
        String inputs = String.join(ErrorMessages.text("sop.step.separator"), missing.stream()
                .map(String::valueOf)
                .map(name -> switch (name) {
                    case "fileUrl", "sopContent", "skuCode", "complexity" ->
                            ErrorMessages.text("sop.step.input." + name);
                    default -> name;
                })
                .toList());
        return ErrorMessages.text("sop.step.missingInputs", "step", step, "inputs", inputs);
    }

    /**
     * 解析参数映射
     */
    private Map<String, Object> resolveParams(Map<String, String> paramsMapping,
                                               Map<String, Object> context,
                                               Map<String, Object> outputs) {
        Map<String, Object> params = new HashMap<>();

        if (paramsMapping == null) {
            return params;
        }

        for (Map.Entry<String, String> entry : paramsMapping.entrySet()) {
            String paramName = entry.getKey();
            String expression = entry.getValue();

            Object value = resolveExpression(expression, context, outputs);
            if (value != null) {
                params.put(paramName, value);
            }
        }

        return params;
    }

    /**
     * 解析表达式
     */
    private Object resolveExpression(String expression, Map<String, Object> context, Map<String, Object> outputs) {
        if (expression == null) {
            return null;
        }

        // 处理 #{xxx} 格式的表达式
        Pattern pattern = Pattern.compile("#\\{([^}]+)\\}");
        Matcher matcher = pattern.matcher(expression);

        if (matcher.matches()) {
            String path = matcher.group(1);
            return resolvePath(path, context, outputs);
        } else if (expression.startsWith("#{") && expression.endsWith("}")) {
            String path = expression.substring(2, expression.length() - 1);
            return resolvePath(path, context, outputs);
        }

        // 直接返回字面值
        return expression;
    }

    /**
     * 解析路径表达式
     */
    @SuppressWarnings("unchecked")
    private Object resolvePath(String path, Map<String, Object> context, Map<String, Object> outputs) {
        String[] parts = path.split("\\.");

        // 首先在 context 中查找
        Object current = context.get(parts[0]);

        // 如果没找到，在 outputs 中查找
        if (current == null) {
            current = outputs.get(parts[0]);
        }

        if (current == null) {
            return null;
        }

        // 遍历路径
        for (int i = 1; i < parts.length; i++) {
            if (current instanceof Map) {
                current = ((Map<String, Object>) current).get(parts[i]);
            } else {
                return null;
            }

            if (current == null) {
                return null;
            }
        }

        return current;
    }

    /**
     * 构建 ToolCall 对象
     */
    private ToolCall buildToolCall(String toolName, Map<String, Object> params) {
        ToolCall toolCall = new ToolCall();
        toolCall.setId(UUID.randomUUID().toString());
        toolCall.setType("function");

        ToolCall.FunctionCall function = new ToolCall.FunctionCall();
        function.setName(toolName);

        try {
            function.setArguments(objectMapper.writeValueAsString(params));
        } catch (Exception e) {
            function.setArguments("{}");
        }

        toolCall.setFunction(function);
        return toolCall;
    }

    /**
     * 工具链配置内部类
     */
    private static class ToolChainConfig {
        private List<ToolStep> tools;

        public List<ToolStep> getTools() {
            return tools != null ? tools : new ArrayList<>();
        }

        public void setTools(List<ToolStep> tools) {
            this.tools = tools;
        }
    }

    /**
     * 工具步骤内部类
     */
    private static class ToolStep {
        private String toolName;
        private Map<String, String> paramsMapping;
        private String outputKey;

        public String getToolName() { return toolName; }
        public void setToolName(String toolName) { this.toolName = toolName; }
        public Map<String, String> getParamsMapping() { return paramsMapping; }
        public void setParamsMapping(Map<String, String> paramsMapping) { this.paramsMapping = paramsMapping; }
        public String getOutputKey() { return outputKey; }
        public void setOutputKey(String outputKey) { this.outputKey = outputKey; }
    }
}

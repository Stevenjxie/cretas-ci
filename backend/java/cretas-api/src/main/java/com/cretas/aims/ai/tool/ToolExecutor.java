package com.cretas.aims.ai.tool;

import com.cretas.aims.ai.dto.ToolCall;

import java.util.Map;
import java.util.Set;

/**
 * Tool 执行器接口
 *
 * 负责执行 LLM 调用的工具。
 * 每个工具实现此接口以处理特定的 Function Calling 请求。
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2026-01-06
 */
public interface ToolExecutor {

    // ==================== Governance Enums ====================

    enum ActionType { READ, WRITE, UPDATE, DELETE, GENERATE, NOTIFY, ANALYZE }

    enum RiskLevel { LOW, MEDIUM, HIGH, CRITICAL }

    /**
     * 访问模式 (spec §8.2 读写声明化): 工具对业务数据是只读还是会产生副作用。
     *
     * <p>与 {@link ActionType} 的区别: {@code ActionType} 是治理元数据 (7 个值, 默认 READ,
     * 仅 60/590 个工具覆写), 用于统计与展示; {@code AccessMode} 是<b>安全判定</b>的二值声明,
     * 默认 {@link #WRITE} (fail-closed), 由 CI 强制全量覆盖。
     */
    enum AccessMode { READ, WRITE }

    // ==================== Core Methods ====================

    /**
     * 获取工具名称（必须与 Tool Definition 中的 name 一致）
     *
     * @return 工具名称，如 "create_new_intent"
     */
    String getToolName();

    /**
     * 获取工具描述（用于生成 Tool Definition）
     *
     * @return 工具描述，LLM 根据此描述判断何时调用
     */
    String getDescription();

    /**
     * 获取工具参数定义（JSON Schema 格式）
     *
     * @return 参数定义，用于生成 Tool Definition
     * @example
     * {
     *   "type": "object",
     *   "properties": {
     *     "intent_code": {"type": "string", "description": "意图代码"},
     *     "intent_name": {"type": "string", "description": "意图名称"}
     *   },
     *   "required": ["intent_code", "intent_name"]
     * }
     */
    Map<String, Object> getParametersSchema();

    /**
     * 执行工具调用
     *
     * @param toolCall LLM 返回的工具调用对象（包含参数 JSON）
     * @param context 执行上下文（工厂ID、用户ID等）
     * @return 执行结果（JSON 字符串），将作为 tool_call_result 返回给 LLM
     * @throws Exception 执行失败时抛出异常
     */
    String execute(ToolCall toolCall, Map<String, Object> context) throws Exception;

    /**
     * 工具是否启用
     *
     * @return true 表示可用，false 表示禁用
     */
    default boolean isEnabled() {
        return true;
    }

    /** Skip discovery and recommendations while retaining named resolution under runtime policy. */
    default boolean isGatewayOnly() {
        return false;
    }

    /**
     * 工具是否需要特殊权限
     *
     * @return true 表示需要权限校验
     */
    default boolean requiresPermission() {
        return false;
    }

    /**
     * 检查用户角色是否有权限使用此工具
     *
     * @param userRole 用户角色
     * @return true 表示有权限
     */
    default boolean hasPermission(String userRole) {
        return true;
    }

    /**
     * S6 (2026-11-03): 此工具在 AI 路径上<b>另外</b>要求的角色 (与 {@link #getRequiredPermissions()} 是「且」)。
     * 用于工具读的数据在 App 里只经 {@code @RequireRole} 接口给到、而工具本身又带写权限码的情形
     * (例: 改预警规则要 system:read_write, 但预警规则在 App 里只给管理员看)。
     * 平台管理员与 {@code RequireRoleInterceptor} 一致, 总是放行。默认空 = 不额外限制。
     */
    default java.util.Set<String> getRequiredRoles() {
        return java.util.Set.of();
    }

    /**
     * W9 红线 (AI-RBAC 系统性收口): 此工具在 AI 路径上要求的权限码 (module:action 格式,
     * 与 controller {@code @RequirePermission} 同源)。返回任一权限即可执行 (requireAll=false 语义)。
     *
     * <p><b>背景</b> (Fable Wave5/6/7 系统性审计): #704 只给 4 个工具加了 AI 路径鉴权, 但整类敏感写工具
     * (customer_delete / order_delete / finance_invoice_approve / transfer_approve / user_*  等 118 个)
     * 在 AI 对话路径上 <b>完全无鉴权</b> —— 默认 {@link #requiresPermission()}=false +
     * 默认 {@link #hasPermission(String)}=true, 而 W0 WriteGuard 只做
     * 可见性过滤 / 写确认门, 都不做角色鉴权。低权角色经 AI 对话即可删客户/订单/发票、批转账。
     *
     * <p>本方法让工具声明所需权限, 由中央 {@link ToolRbacEnforcer} 在 <b>所有执行路径</b>
     * (ToolDispatch / DynamicToolSelection-autoplan / SkillExecutor / ToolRouter / LlmIntentFallback /
     * IntentExecutionOrchestrator) 统一用 {@link com.cretas.aims.service.PermissionService} 矩阵校验,
     * 与 HTTP 面 RBAC 口径完全一致 (fail-closed)。
     *
     * <p>返回空集合 = 此工具不声明 AI 路径权限要求 (中央 enforcer 会回退到内置名称→权限映射;
     * 若映射也未命中则放行, 保持原 W0 写确认行为不变, 避免误伤 118 个混合写工具中的良性生成类)。
     *
     * @return 所需权限码集合 (任一即可); 空集合表示不声明显式要求
     */
    default Set<String> getRequiredPermissions() {
        return Set.of();
    }

    /**
     * 与 {@link #getRequiredPermissions()} 是「且」: 过了那一组之后, 还须持有这里任一权限码。
     * 用于数据在 App 里只出现在某个模块页面上的工具 (例如财务报表只在「经营分析」页), 对话与 App 同口径。
     *
     * @return 另需的权限码集合 (任一即可); 空集合表示没有额外要求
     */
    default Set<String> getAlsoRequiredPermissions() {
        return Set.of();
    }

    /**
     * 能力属性「全厂写」: 本工具一次操作影响整个工厂 (例如会计期间结账 / 反结账), 没有可按创建人裁剪的单据归属。
     *
     * <p>声明为 true ⇒ 准入时调用者须有全工厂数据范围, 与 Web 端
     * {@link com.cretas.aims.security.DataScopeRouteInterceptor} 对同一操作的判定一致; 预览阶段同样拒绝
     * (预览会返回全厂汇总数)。由中央 {@link ToolRbacEnforcer} 判, 不按工具名。默认 false。
     */
    default boolean isFactoryWideWrite() {
        return false;
    }

    /**
     * 工具是否支持预览模式（TCC 确认流第一阶段）
     *
     * 支持预览的工具在 previewOnly=true 时返回操作预览而不执行，
     * 用户确认后再通过 confirm 流程真正执行。
     *
     * @return true 表示支持预览
     */
    default boolean supportsPreview() {
        return false;
    }

    /** A preview that reads protected data must apply the tool's permission gate. */
    default boolean requiresPermissionForPreview() {
        return false;
    }

    /**
     * 确认前状态核对 (INTENT-DISTILL 写入确认, Fable 审阅 §8.2): 用户点确认时服务端重跑一次预览,
     * 把这次读到的改前值 ({@code currentValues}) 与铸凭据时记下的改前值逐字段比对, 不一致就拒绝执行。
     *
     * <p>预览给不出改前值的工具没法比对, 默认按「无法核对」拒绝确认 (fail-closed, 回「请到业务页面操作」,
     * 不回「请重新预览」—— 重新预览还是给不出, 会变成死循环)。只有<b>只新建记录</b>的工具可以覆盖为 true:
     * 它没有「别人在这期间改过」的对象, 确认时仍会重跑预览, 预览不再通过 (前提条件变了) 照样拒绝。
     * 执行时按当时数据重算的派生值 (如移动平均价) 或提交后系统按当时数据跑的后续动作 (如自动排程) 不算改已有行;
     * 用户在预览里看过、执行会照着改的已有记录 (状态、数量、已收、分配) ⛔ 不许返回 true, 应该在预览里给出
     * currentValues。闸: {@code WriteToolPriorStateDeclarationContractTest}。</p>
     */
    default boolean previewCreatesNewRecordOnly() {
        return false;
    }

    /**
     * 预览执行结果（不实际执行操作）
     *
     * 默认实现必须 fail closed。支持预览的工具需要显式覆盖本方法，避免“预览”请求
     * 退化为真实 {@link #execute(ToolCall, Map)} 调用。
     *
     * @param toolCall LLM 返回的工具调用对象
     * @param context 执行上下文（工厂ID、用户ID等）
     * @return 预览结果（JSON 字符串），包含 status=PREVIEW
     * @throws Exception 预览失败时抛出异常
     */
    default String preview(ToolCall toolCall, Map<String, Object> context) throws Exception {
        throw new UnsupportedOperationException(
                "Tool '" + getToolName() + "' does not implement a safe preview");
    }

    // ==================== Governance Metadata (default methods) ====================

    /**
     * 工具操作类型（READ/WRITE/UPDATE/DELETE/GENERATE/NOTIFY/ANALYZE）
     */
    default ActionType getActionType() {
        return ActionType.READ;
    }

    /**
     * 工具风险等级（LOW/MEDIUM/HIGH/CRITICAL）
     */
    default RiskLevel getRiskLevel() {
        return RiskLevel.LOW;
    }

    /**
     * 访问模式声明 (spec §8.2)。<b>未声明一律按 {@link AccessMode#WRITE} 处理 — fail-closed。</b>
     *
     * <p><b>为什么必须 fail-closed</b>: 在本方法之前, "这是不是写操作" 完全由
     * {@link WriteGuardService#isWriteTool(ToolExecutor)} 的<b>运行时启发式</b>(工具名后缀 +
     * {@code ActionType})猜出来。启发式漏判的写工具会同时绕过 W0 写确认闸和 demo 租户只读闸 —
     * 实测漏判 17 个真写工具 (canvas_add_field / dictionary_add / scale_add_device /
     * page_component_add / restaurant_wastage_record ... 名字里没有任何写动词后缀, 却直接
     * {@code repository.save(...)}）。把默认值定成 READ 会让每一个漏声明的新工具重蹈覆辙;
     * 定成 WRITE 时最坏结果只是多一次确认 (over-block 是安全方向)。
     *
     * <p><b>声明纪律</b>: 拿不准就留 WRITE。声明为 READ 意味着承诺该工具及其调用的所有下游
     * service 都不产生持久化副作用。CI ({@code ToolAccessModeDeclarationTest}) 会交叉校验声明与
     * 启发式: 启发式判 WRITE 而声明 READ → 构建失败 (危险方向); 启发式判 READ 而声明 WRITE →
     * 允许 (安全方向, 正是上面 17 个漏判工具的修复形态)。
     *
     * @return READ = 纯查询, 无副作用; WRITE = 有副作用 (创建/更新/删除/外发/状态流转)
     */
    default AccessMode getAccessMode() {
        return AccessMode.WRITE;
    }

    /**
     * 工具版本号（语义化版本）
     */
    default String getVersion() {
        return "1.0.0";
    }

    /**
     * 废弃通知。返回 null 表示工具仍然活跃；非 null 表示已废弃，内容为迁移说明。
     */
    default String getDeprecationNotice() {
        return null;
    }

    /**
     * 工具所属领域标签，用于多维索引和治理分析。
     * 空集合表示未标注（将被治理审计标记为需要补充）。
     */
    default Set<String> getDomainTags() {
        return Set.of();
    }

    /**
     * 该工具属于哪个工作台岗位；不属于任何岗位时返回 {@code null}。
     *
     * <p>默认 {@code null} —— 全仓绝大多数 Tool 没有岗位归属，让它们保持沉默比
     * 逼每个类都声明一次更诚实。只有注释里带 {@code Sprint 8 P4x <岗位> Workdesk}
     * 显式标记的工具才覆写此方法。
     *
     * <p>⚠️ 与 {@link #hasPermission(String)} 正交，<b>不要用它做权限判断</b>：
     * 这里返回 null 只意味着「这不是某个岗位的日常活」，不意味着谁都不能调。
     * 权限回答「我能不能调」（安全），岗位回答「这是不是我的活」（发现性）。
     */
    default WorkdeskRole workdeskRole() {
        return null;
    }
}

package com.cretas.aims.ai.tool;

import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.service.intent.FrontlineAiWriteGrantService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;

/**
 * W9 红线 (AI-RBAC 系统性收口): AI Tool 执行链的 <b>中央 RBAC 强制点</b>。
 *
 * <p><b>问题</b> (Fable Wave5/6/7 系统性审计): #704 只给 4 个 tool 加了 AI 路径鉴权, 但整类敏感写工具
 * 仍无鉴权 —— 118 个写工具 (customer_delete / order_delete / finance_invoice_approve /
 * transfer_approve / user_create / password_reset / period_confirm_close 等) 默认
 * {@code requiresPermission()=false} + {@code hasPermission()=true}, AI 对话路径上低权角色即可执行。
 * W0 {@link WriteGuardService} 只是"确认门"(用户点确认即放行), 不做角色鉴权。
 *
 * <p><b>为什么需要中央点而不是逐 tool</b>: 共 6 条执行路径都直接 {@code tool.execute()}
 * (ToolDispatchService SITE B / DynamicToolSelectionService SITE C / SkillExecutorImpl SITE D /
 * ToolRouterServiceImpl SITE E / LlmIntentFallbackClientImpl SITE F / IntentExecutionOrchestrator
 * SITE A), 没有单一 Java choke point。逐 tool 加 {@code ToolRbacGuard} (像 #704) 易漏新 tool 且
 * 只在声明的路径生效。本 enforcer 与 W0 WriteGuard <b>在同样 6 个 SITE 紧邻调用</b>, 一处声明、
 * 全路径覆盖。
 *
 * <p><b>鉴权口径</b>: 复用 {@link ToolRbacGuard#hasAnyPermission} → 同 controller 的
 * {@link com.cretas.aims.service.PermissionService} 矩阵 (按 userId 加载 User + 工厂级权限),
 * 与 HTTP 面 {@code @RequirePermission} 完全一致。<b>fail-closed</b>: 解析失败/缺 userId → 拒绝。
 *
 * <p><b>权限来源 (两层)</b>:
 * <ol>
 *   <li>工具自身 {@link ToolExecutor#getRequiredPermissions()} override (最高优先, 显式声明);</li>
 *   <li>本类内置 <b>名称→权限映射</b> {@link #TOOL_PERMISSION_MAP} (覆盖 118 个写工具中的敏感子集,
 *       无需逐文件编辑)。</li>
 * </ol>
 *
 * <p><b>为什么不是 default-deny 所有写工具</b>: 118 个名称含写动词的工具里混有良性的图表/报表/标签
 * <i>生成</i>类 (financial_chart_generate / home_layout_generate / nutrition_label_generate /
 * trace_generate / regulatory_report_generate / revenue_report_generate / scale_config_generate),
 * 它们 by-suffix 命中 {@code _generate} 但实际是只读派生。对未映射写工具 default-deny 会误伤这些合法
 * 流程。因此 enforcer 对 <b>映射命中的敏感工具</b> 强制鉴权 (拒绝越权), 对 <b>未映射写工具</b> 放行
 * (保持原 W0 写确认行为)。安全增量是单调的: 之前所有写工具都无鉴权, 现在敏感子集有了; 无回归。
 */
@Slf4j
@Component
public class ToolRbacEnforcer {

    @Autowired
    private ToolRbacGuard rbacGuard;

    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private FrontlineAiWriteGrantService frontlineWriteGrants;

    /** 缺失时全厂写工具一律拒绝 (fail-closed), 其余工具不受影响。 */
    @Autowired(required = false)
    private BusinessRowScope businessRowScope;

    /**
     * 内置 工具名→所需权限 映射 (任一权限即可)。权限码与 controller {@code @RequirePermission} 同源。
     *
     * <p>覆盖原则: 凡是 <b>删除/审批/资金/用户与权限/库存调整/账期/转账</b> 等真敏感写操作必映射;
     * 良性 *_generate (图表/报表/标签) 故意不映射 (避免误伤只读派生)。
     *
     * <p>口径对齐 (已核 controller @RequirePermission):
     * <ul>
     *   <li>CustomerController <b>写</b> → finance/sales:read_write;
     *       <b>读(客户名单)</b> → sales:read_write|sales:read|finance:read_write|finance:read
     *       (owner 2026-09-06 裁定, 见下表 CRM 段那 8 条只读工具)</li>
     *   <li>InvoiceController → finance/sales:read_write</li>
     *   <li>TransferController → inventory:write</li>
     *   <li>UserController → hr:read_write</li>
     *   <li>SupplierController → finance/procurement:read_write</li>
     *   <li>AccountingPeriod/Voucher → finance:read_write</li>
     *   <li>PurchaseController → finance/procurement:read_write</li>
     * </ul>
     */
    static final Map<String, Set<String>> TOOL_PERMISSION_MAP = Map.ofEntries(
            // ===== CRM: 客户/订单/供应商 (删改建均敏感) =====
            // 客户名单按 owner 2026-09-06 裁定，仅向销售、财务、工厂管理员、运营开放。
            // CustomerListTool 直接调
            // CustomerService#getCustomerList, ⛔ 不经过 CustomerController,
            // 所以 controller 上那道 @RequirePermission 对 AI 路径**一点用都没有**:
            // 不在这里补一条, 生产经理在 HTTP 面被 403, 转头问一句 AI 就拿到全厂名单。
            // 权限码与 CustomerController#getCustomerList 逐字相同 (同一条裁定的两个执行点,
            // 由 CustomerListToolAiPathPermissionTest 钉住两边不许漂)。
            //
            // CustomerListToolAiPathPermissionTest 逐条比对下表 7 个 HTTP 对位的权限：
            // 映射表和工具实际生效的权限都必须与对应的 @RequirePermission 一致。
            // #2075 收紧 customer_active 的自声明权限，使其与 /customers/active 一致。
            //
            //    | tool                         | 它调的 service 方法            | HTTP 对位             |
            //    |------------------------------|-------------------------------|-----------------------|
            //    | customer_list                | getCustomerList               | GET /customers        |
            //    | customer_active              | getActiveCustomers            | /active               |
            //    | customer_search              | searchCustomersByName         | /search               |
            //    | customer_by_type             | getCustomersByType            | /by-type              |
            //    | customer_purchase_history    | getCustomerPurchaseHistory    | /{id}/purchase-history|
            //    | customer_price_memory_query  | CustomerPriceMemoryService    | /{id}/price-memory    |
            //    | customer_crm_status_query    | getCustomerById (+实体解析)   | /{id} + /search       |
            //
            // 🔴 最后那条不在派活的清单里 —— 是按硬约束 8 grep「谁调 CustomerService 的名单方法」
            //    才捞出来的 (⛔ 数调用点, 不是数别人给的工具名)。它看着像「查单个客户的 CRM 状态」,
            //    当时传 customerName 走的是 searchCustomersByName, 且**多条命中时把整份
            //    candidates(完整 CustomerDTO 列表) 原样返回** ⇒ customerName="a" 就是一次名单导出。
            //    (PR-5 #1777 起按名称改走 FactoryEntityResolver: 全名精确命中才取详情, 零命中只列至多
            //    5 个候选的名称 + 区分字段; 名单出口变窄, 但仍按 /search 的码挂门, 不放宽。)
            //
            // ⛔ 故意**没有**映射 customer_stats: 它的默认分支 (不传 customerId) 走的是
            //    getOverallCustomerStatistics + 两张分布表 —— 那三个 HTTP 端点按档 C
            //    「一个客户身份都不吐」显式留开。给它挂四个码会让 AI 面比 HTTP 面更严,
            //    正好破坏本组测试要守的那条「两面逐字相同」不变式。
            //    ⚠️ 残余风险登记在案: customer_stats(customerId=X) 与已关的
            //    /{id}/statistics 同源。它需要调用方**先拿到一个 customerId**, 而产出
            //    customerId 的那 6 条路现在都关了。
            //    ✅ SEC-CUSTSTATS-1201 已收: 余额/账本字段 (currentBalance/creditLimit/creditAvailable/
            //    pendingCollection/receivedAmount) 以前原样返回 —— 只有 sales:read、无财务读、无往来金额授权
            //    的账号经 AI 能看到 web 端藏掉的金额。现在工具与 web 走同一判定 + 同一投影
            //    (ArApAmountAccess.counterpartyOrDenied + canViewCounterpartyLedger +
            //    CounterpartyStatisticsResponse.Customer.from), 钉在 CustomerStatsToolLedgerVisibilityContractTest。
            //    仍在案: 工具本身的四码门槛 (getRequiredPermissions) 与 /{id}/statistics 一致; 默认分支见上。
            //    ✅ SEC-CUSTSTATS-TOTALS-1201: 默认分支的两个全厂余额合计 (totalOutstandingBalance/totalCreditLimit)
            //    与 /overall-statistics 走同一判定 + 同一投影 (CounterpartyStatisticsResponse.customerOverall),
            //    非全厂往来金额范围省略; 计数/分布仍档 C。
            //
            // ⛔ 同样**故意没有**映射 customer_tracking_recent_query: 它走 CustomerRepository
            //    而不是 CustomerService 的名单方法, 且必须**先有 customerId** 才能反查出一个名字
            //    (⛔ 不能枚举)。它的主载荷是跟进记录, 属另一个域, HTTP 侧也不在本票范围。登记而非豁免。
            //
            // ⛔ customer_quality_standard —— 不挂销售/财务四码, 只挂工具自身的质检门 + 做投影 (一份口径):
            //    1) 门: getRequiredPermissions = quality:read | quality:read_write (与 customer-quality NO_APP_PAGE
            //       裁定同码), gated-data-registrations.tsv 登记 RULED, GatedDataToolAiPathPermissionTest 钉住。
            //       必须先有 customerId (⛔ 不能枚举)。使用者是 quality_inspector (L1 sales='-' finance='-'),
            //       挂四码会**打断质检取标准这条业务链**, 没有任何裁定支持那个收紧。
            //    2) 投影 (B563, Steve 12-01 Q2 按 A): 非 ALL 调用者若该客户不在 BusinessRowScope.isCustomerVisible
            //       范围内 (含客户不存在), 只回质检标准本身 (登记标准, 否则工厂默认 + 固定提示), 不回
            //       name/type/industry/notes; 「不存在」与「范围外」走同一分支、回复逐字相同 (不泄露存在性)。
            //       ALL 与范围内客户行为不变; 持 customer:name:view_all (岗位名单或按人授权,
            //       SEC-PERSON-GRANT-1202) 的人不做投影。结果不进会话缓存 (ToolCallRedundancyServiceImpl
            //       强制新查名单)。钉子: CustomerQualityStandardScopeContractTest、CustomerNameViewAllGrantContractTest。
            //
            // ⛔ sku_assemble —— 不挂销售/财务名单门, 但**不是不挂门**: 工具自身门与 App
            //    ProductTypeController#assembleSku 同码 (production:read_write | rd:read_write),
            //    由 GatedDataToolAiPathPermissionTest 的 RULED 登记钉住。名录泄漏已在工具里改掉:
            //    原来「按名字没匹配上」回 availableCustomers = 全部活跃客户名字, 后改为 activeCustomerCount;
            //    SEC-CUSTSTATS-SKU-1201 起计数也去掉, 客户只在调用者可见范围内 (BusinessRowScope.isCustomerVisible)
            //    按 id / 唯一精确全名解析, 钉在 SkuAssembleToolCustomerScopeContractTest。
            //    给整个工具挂销售/财务码会改变「谁能建 SKU」(裁定不管这件事)。
            //
            // ⚠️ 上面这 4 条「登记不挂门」由 CustomerListToolAiPathPermissionTest 的
            //    REGISTERED_NOT_GATED 表钉住 —— 那张表和本注释是同一件事的两处表述, 但
            //    测试那份是**可执行**的: 新增一个碰客户数据的工具而不登记, 它当场红。
            Map.entry("customer_list",
                    Set.of("sales:read_write", "sales:read", "finance:read_write", "finance:read")),
            Map.entry("customer_active",
                    Set.of("sales:read_write", "sales:read", "finance:read_write", "finance:read")),
            Map.entry("customer_search",
                    Set.of("sales:read_write", "sales:read", "finance:read_write", "finance:read")),
            Map.entry("customer_by_type",
                    Set.of("sales:read_write", "sales:read", "finance:read_write", "finance:read")),
            Map.entry("customer_purchase_history",
                    Set.of("sales:read_write", "sales:read", "finance:read_write", "finance:read")),
            Map.entry("customer_price_memory_query",
                    Set.of("sales:read_write", "sales:read", "finance:read_write", "finance:read")),
            Map.entry("customer_crm_status_query",
                    Set.of("sales:read_write", "sales:read", "finance:read_write", "finance:read")),
            // 🔴🔴 第二把尺子 (「声明了 CustomerService / CustomerRepository 字段」) 才量出来的:
            //    上面 7 条是按「谁调 CustomerService 的名单方法」枚举的, 而 workdesk 下的
            //    customer_priority_query **直接走 CustomerRepository**, 那把尺子看不见它。
            //    它分页拉活跃客户 (limit 最大 200) 并逐条回 customerId + customerName +
            //    customerCode + contactPerson + **contactPhone** ⇒ 比 /active 还多两列联系方式。
            //    ⛔ 它没有 HTTP 对位方法 (workdesk 专用工具), 所以钉一致性那条断言按
            //    「等于裁定四码」直接断言, 而不是反射某个 controller 方法。
            Map.entry("customer_priority_query",
                    Set.of("sales:read_write", "sales:read", "finance:read_write", "finance:read")),
            //
            // 🔴🔴 第二把尺子 (「声明了 CustomerService / CustomerRepository 字段」) 补量出来的 CRM 工具。
            //    第一把尺子只看「调 CustomerService 名单方法」, 下面这几个走各自的
            //    CRM 记录仓库 (通话/商机/微信) 再**逐行反查客户名**, 那把尺子完全看不见它们,
            //    而它们都是**全厂枚举**: findByFactoryId...(factoryId) 取全部记录, 每行回 customerName
            //    ⇒ 有多少个有 CRM 活动的客户就吐多少个名字。
            Map.entry("call_record_followup_pending", Set.of("sales:read_write", "sales:read", "finance:read_write", "finance:read")),
            Map.entry("opportunity_stage_alert", Set.of("sales:read_write", "sales:read", "finance:read_write", "finance:read")),
            Map.entry("wechat_record_recent_query", Set.of("sales:read_write", "sales:read", "finance:read_write", "finance:read")),
            // 同域的两个**写**工具: 按本表既有的 customer_create 口径挂 sales:read_write
            // (⛔ 不挂只读码 —— 只读码会让 sales:read 的角色写 CRM 记录)。
            // 它们的码是裁定四码的子集, 所以完备性断言认它们「已挂门」。
            Map.entry("opportunity_transition_stage", Set.of("sales:read_write")),
            Map.entry("wechat_record_create", Set.of("sales:read_write")),
            Map.entry("customer_create", Set.of("sales:read_write", "finance:read_write")),
            Map.entry("customer_update", Set.of("sales:read_write", "finance:read_write")),
            Map.entry("customer_delete", Set.of("sales:read_write", "finance:read_write")),
            Map.entry("order_create", Set.of("sales:read_write")),
            Map.entry("order_update", Set.of("sales:read_write")),
            Map.entry("order_delete", Set.of("sales:read_write")),
            Map.entry("supplier_create", Set.of("procurement:read_write", "finance:read_write")),
            Map.entry("supplier_delete", Set.of("procurement:read_write", "finance:read_write")),
            Map.entry("sales_need_create", Set.of("sales:read_write")),
            Map.entry("return_order_create", Set.of("sales:read_write", "procurement:read_write")),

            // ===== 财务: 发票/账期/凭证/采购财审 (资金路径, 最高敏感) =====
            Map.entry("finance_payment_record", Set.of("finance:read_write")),
            Map.entry("finance_invoice_approve", Set.of("finance:read_write")),
            Map.entry("purchase_finance_approve", Set.of("finance:read_write")),
            Map.entry("period_request_close", Set.of("finance:read_write")),
            Map.entry("period_confirm_close", Set.of("finance:read_write")),
            Map.entry("period_reopen", Set.of("finance:read_write")),
            Map.entry("voucher_generate", Set.of("finance:read_write")),
            Map.entry("voucher_batch_generate", Set.of("finance:read_write")),

            // ===== 采购 =====
            Map.entry("purchase_order_create", Set.of("procurement:read_write")),
            Map.entry("purchase_order_approve", Set.of("procurement:read_write")),
            Map.entry("procurement_order_create", Set.of("procurement:read_write")),
            Map.entry("requisition_create", Set.of("procurement:read_write")),

            // ===== 库存/调拨/批次 (越权动库存) =====
            Map.entry("transfer_create", Set.of("inventory:write", "warehouse:read_write")),
            Map.entry("transfer_approve", Set.of("inventory:write", "warehouse:read_write")),
            Map.entry("inventory_freeze", Set.of("inventory:write", "warehouse:read_write")),
            Map.entry("material_batch_create", Set.of("warehouse:read_write", "inventory:write")),
            Map.entry("material_batch_reserve", Set.of("warehouse:read_write", "inventory:write")),
            Map.entry("material_batch_release", Set.of("warehouse:read_write", "inventory:write")),
            Map.entry("batch_consumption_adjust", Set.of("warehouse:read_write", "inventory:write")),
            Map.entry("conversion_rate_update", Set.of("warehouse:read_write", "production:read_write")),

            // ===== HR / 用户与权限 (越权改人/批假/分配角色, 最高敏感) =====
            Map.entry("user_create", Set.of("hr:read_write", "system:read_write")),
            Map.entry("user_disable", Set.of("hr:read_write", "system:read_write")),
            Map.entry("user_role_assign", Set.of("system:read_write")),
            Map.entry("password_reset", Set.of("system:read_write", "hr:read_write")),
            Map.entry("hr_leave_approve", Set.of("hr:read_write")),

            // ===== 生产/计划/工序 (写库存/排程) =====
            Map.entry("production_plan_create", Set.of("production:read_write")),
            Map.entry("production_batch_create", Set.of("production:read_write")),
            Map.entry("plan_update", Set.of("production:read_write", "scheduling:read_write")),
            Map.entry("work_process_config_update", Set.of("production:read_write")),
            Map.entry("work_process_task_assign", Set.of("production:read_write")),
            Map.entry("ecn_approve", Set.of("production:read_write")),

            // ===== 出货 (发货是资金/库存出口) =====

            // ===== 系统/配置/告警规则/定时任务 (改全局行为) =====
            Map.entry("factory_feature_toggle", Set.of("system:read_write")),
            Map.entry("config_reset", Set.of("system:read_write")),
            Map.entry("alert_rule_create", Set.of("system:read_write")),
            Map.entry("alert_rule_update", Set.of("system:read_write")),
            Map.entry("alert_rule_delete", Set.of("system:read_write")),
            Map.entry("alert_rule_toggle", Set.of("system:read_write")),
            Map.entry("rule_create", Set.of("system:read_write")),
            Map.entry("rule_update", Set.of("system:read_write")),
            Map.entry("rule_delete", Set.of("system:read_write")),
            Map.entry("rule_toggle", Set.of("system:read_write")),
            Map.entry("scheduled_task_create", Set.of("system:read_write")),
            Map.entry("scheduled_task_update", Set.of("system:read_write")),
            Map.entry("scheduled_task_delete", Set.of("system:read_write")),
            Map.entry("scheduled_task_toggle", Set.of("system:read_write")),
            // approval_action_execute 不在此表 (APPROVAL-INTENT-PERM-1203): 授权 = 审批引擎「当前节点处理人」判定
            // (ApprovalActionExecuteTool#check: 本厂在职账号重读 + canTransition + canActAtNode(expectedNodeId),
            // 预览与执行共用; 引擎写入前 B273c 再重读一次)。system:read_write 是系统配置权限, 财务经理等节点处理人
            // 本来就没有, 拿它拦会让真正的处理人点预览就 NO_PERMISSION。

            // ===== 餐饮 (业态写) =====
            Map.entry("restaurant_sales_plan_create", Set.of("restaurant:read_write")),
            Map.entry("restaurant_shift_create", Set.of("restaurant:read_write")),

            // ===== 定价策略 (改售价直接影响营收) =====
            Map.entry("pricing_strategy_create", Set.of("sales:read_write", "finance:read_write")),
            Map.entry("pricing_strategy_update", Set.of("sales:read_write", "finance:read_write")),
            Map.entry("pricing_strategy_toggle", Set.of("sales:read_write", "finance:read_write"))
            // S6 (2026-10-29): tools that read permission-gated data declare their codes on the tool itself
            // (getRequiredPermissions / role gate), pinned per method by GatedDataToolAiPathPermissionTest.
    );

    /** Kept in sync with RequireRoleInterceptor: platform admins pass every role requirement. */
    public static final Set<String> PLATFORM_ADMIN_ROLES = Set.of("super_admin", "platform_admin", "developer", "platform_super_admin");

    /**
     * 中央鉴权判定。在 <b>每个 tool 执行 SITE</b> 紧邻 W0 WriteGuard 调用。
     *
     * @param tool    待执行工具
     * @param context tool 执行上下文 (须含 userId 才能鉴权; 见 {@link ToolRbacGuard})
     * @return 判定结果 (allowed=true 放行; allowed=false 含拒绝文案)
     */
    public Decision check(ToolExecutor tool, Map<String, Object> context) {
        if (tool == null) {
            return Decision.allow();
        }
        Decision permission = checkPermissions(tool, context);
        return permission.isAllowed() ? checkFactoryWideWrite(tool, context) : permission;
    }

    /**
     * 「全厂写」工具 ({@link ToolExecutor#isFactoryWideWrite()}) 须全工厂数据范围, 与 Web 端
     * 期间、月结和批量生成凭证等 Web 操作使用同一范围判定 ({@link BusinessRowScope})。
     * 全厂写须由可解析的工厂主体发起。范围读不出来时拒绝。预览与执行都检查此范围。
     */
    public Decision checkFactoryWideWrite(ToolExecutor tool, Map<String, Object> context) {
        if (tool == null || !tool.isFactoryWideWrite()) {
            return Decision.allow();
        }
        Object factory = context == null ? null : context.get("factoryId");
        boolean wholeFactory = false;
        try {
            AuthenticatedActor subject = rbacGuard.subjectOf(context).orElse(null);
            wholeFactory = businessRowScope != null && subject != null && !subject.isPlatformAdmin() && factory != null
                    && businessRowScope.creatorIdsForSubject(factory.toString(), subject) == null;
        } catch (RuntimeException e) {
            log.warn("AI-RBAC 全厂数据范围判定失败, fail-closed 拒绝: tool={}, error={}",
                    tool.getToolName(), e.getMessage());
        }
        if (wholeFactory) {
            return Decision.allow();
        }
        log.warn("AI-RBAC 全厂写拒绝: tool={}, factoryId={}, userId={}", tool.getToolName(), factory,
                context != null ? context.get("userId") : null);
        return Decision.deny(String.format("「%s」是全工厂操作，需要全工厂数据范围，未执行任何操作。"
                        + "需要的话请工厂总监在网页后台「角色权限 → 数据范围」调整本岗位，或请有全工厂范围的同事操作。",
                ToolRbacGuard.actionLabel(tool.getToolName())), Set.of());
    }

    private Decision checkPermissions(ToolExecutor tool, Map<String, Object> context) {
        boolean withdrawal = "hr_leave_withdraw".equals(tool.getToolName());
        boolean leaveSubmit = "hr_leave_submit".equals(tool.getToolName());
        if (leaveSubmit) {
            String role = rbacGuard.roleOf(context);
            if (role == null || frontlineWriteGrants == null) {
                return Decision.deny("无法核对当前登录人和工厂，未办理请假。", Set.of());
            }
            var denial = frontlineWriteGrants.leaveSubmitDenial((String) context.get("factoryId"), role);
            if (denial.isPresent()) {
                return Decision.deny(denial.get(), Set.of());
            }
        }
        Set<String> roles = tool.getRequiredRoles();
        if (roles != null && !roles.isEmpty()) {
            String role = rbacGuard.roleOf(context);
            if (role == null || !(roles.contains(role) || PLATFORM_ADMIN_ROLES.contains(role))) {
                log.warn("S6 AI-RBAC 角色拒绝: tool={}, requiredRoles={}, userId={}", tool.getToolName(), roles,
                        context != null ? context.get("userId") : null);
                return Decision.deny(rbacGuard.denyMessage(context, tool.getToolName()), Set.of());
            }
        }
        Set<String> required = resolveRequiredPermissions(tool);
        if (required.isEmpty()) {
            // 未声明也未映射 → 放行 (保持原 W0 写确认行为, 不引入新拒绝)。
            return Decision.allow();
        }
        String[] codes = required.toArray(new String[0]);
        boolean ok = (leaveSubmit || withdrawal) ? required.stream().anyMatch(code -> rbacGuard.hasFreshPermission(context, code))
                : rbacGuard.hasAnyPermission(context, codes);
        if (ok) {
            if (withdrawal) {
                String role = rbacGuard.roleOf(context);
                if (role == null || frontlineWriteGrants == null) {
                    return Decision.deny("无法核对当前登录人和工厂，未撤回请假。", Set.of());
                }
                var denial = frontlineWriteGrants.leaveSubmitDenial((String) context.get("factoryId"), role);
                if (denial.isPresent()) {
                    return Decision.deny(denial.get(), Set.of());
                }
            }
            // 另一组「且」要求 (任一即可): 例如报表数据在 App 里只出现在某个模块的页面上, 对话也要那个模块
            Set<String> also = tool.getAlsoRequiredPermissions();
            if (also != null && !also.isEmpty()) {
                String[] alsoCodes = also.toArray(new String[0]);
                if (!rbacGuard.hasAnyPermission(context, alsoCodes)) {
                    log.warn("AI-RBAC 模块拒绝: tool={}, alsoRequiredAny={}, userId={}", tool.getToolName(), also,
                            context != null ? context.get("userId") : null);
                    return Decision.deny(rbacGuard.denyMessage(context, tool.getToolName(), alsoCodes), also);
                }
            }
            return Decision.allow();
        }
        String action = tool.getToolName();
        String msg = rbacGuard.denyMessage(context, action, codes);
        log.warn("W9 AI-RBAC 拒绝: tool={}, requiredAny={}, userId={}",
                action, required, context != null ? context.get("userId") : null);
        return Decision.deny(msg, required);
    }

    /**
     * 便捷判定: 仅需 boolean (用于异常型 SITE — ToolRouter/Skill/AutoPlan)。
     */
    public boolean isAllowed(ToolExecutor tool, Map<String, Object> context) {
        return check(tool, context).isAllowed();
    }

    /**
     * 解析工具所需权限: 先看 tool 自身 override, 再回退内置映射。
     */
    public Set<String> resolveRequiredPermissions(ToolExecutor tool) {
        if (tool == null) {
            return Set.of();
        }
        // AI payment confirmation is finance-only even though the page also accepts sales.
        if ("finance_payment_record".equals(tool.getToolName()) && TOOL_PERMISSION_MAP.containsKey(tool.getToolName())) {
            return TOOL_PERMISSION_MAP.get(tool.getToolName());
        }
        Set<String> declared = tool.getRequiredPermissions();
        if (declared != null && !declared.isEmpty()) {
            return declared;
        }
        Set<String> mapped = TOOL_PERMISSION_MAP.get(tool.getToolName());
        return mapped != null ? mapped : Set.of();
    }

    /** 拒绝文案 (供 SITE 直接复用, 与 ToolRbacGuard.denyMessage 一致)。 */
    public String denyMessage(ToolExecutor tool, Map<String, Object> context) {
        if (tool == null) {
            return "无效的操作。";
        }
        if (tool.isFactoryWideWrite()) {
            Decision decision = check(tool, context);
            if (!decision.isAllowed()) {
                return decision.getMessage();
            }
        }
        Set<String> required = resolveRequiredPermissions(tool);
        return rbacGuard.denyMessage(context, tool.getToolName(),
                required.toArray(new String[0]));
    }

    /**
     * 鉴权判定结果。
     */
    public static final class Decision {
        private final boolean allowed;
        private final String message;
        private final Set<String> requiredPermissions;

        private Decision(boolean allowed, String message, Set<String> requiredPermissions) {
            this.allowed = allowed;
            this.message = message;
            this.requiredPermissions = requiredPermissions;
        }

        public static Decision allow() {
            return new Decision(true, null, Set.of());
        }

        public static Decision deny(String message, Set<String> requiredPermissions) {
            return new Decision(false, message, requiredPermissions);
        }

        public boolean isAllowed() {
            return allowed;
        }

        public String getMessage() {
            return message;
        }

        public Set<String> getRequiredPermissions() {
            return requiredPermissions;
        }
    }
}

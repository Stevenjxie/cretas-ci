package com.cretas.aims.ai.tool.gateway.readperm;

import com.cretas.aims.ai.tool.ToolExecutor;

import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 读工具的权限声明 (AI-LLM-TOOLS-P01 ②)。
 *
 * <p>声明来源两层 (与 {@code ToolRbacEnforcer#TOOL_PERMISSION_MAP} 同形, 不逐文件改 590 个工具):
 * <ol>
 *   <li>工具自身 {@link ToolExecutor#getRequiredPermissions()} 非空 → 工具级已声明;</li>
 *   <li>本类 {@link #FIELD_DECLARATIONS}: 工具会返回哪些敏感字段类 (金额/成本/单价/应收)。</li>
 * </ol>
 * 两层都没有 = 未声明 → 默认拒绝 (shadow 下只记 would-deny UNDECLARED)。
 */
public final class ToolReadPermissionRegistry {

    private ToolReadPermissionRegistry() {
    }

    // B567: tool-level read declarations for tools whose existing central RBAC
    // map or a same-domain sibling establishes the permission set. Any-of.
    private static final Set<String> CUSTOMER_READ = Set.of(
            "sales:read", "sales:read_write", "finance:read", "finance:read_write");
    private static final Set<String> PRODUCTION_READ = Set.of("production:read", "production:read_write");
    private static final Set<String> MATERIAL_READ = Set.of(
            "inventory:read", "inventory:read_write", "warehouse:read", "warehouse:read_write");
    private static final Set<String> SHIPMENT_READ = Set.of(
            "sales:read", "sales:read_write", "warehouse:read", "warehouse:read_write");
    private static final Set<String> ANALYTICS_READ = Set.of("analytics:read", "analytics:read_write");
    // Steve 2026-12-07 Q1/Q2/Q6: active authenticated user in the same factory.
    static final Set<String> LOGIN_ONLY_TOOLS = Set.of(
            "approval_pending_query", "trace_batch", "scale_list_devices");
    static final Map<String, Set<String>> TOOL_DECLARATIONS = Map.ofEntries(
            Map.entry("customer_by_type", CUSTOMER_READ),
            Map.entry("customer_list", CUSTOMER_READ),
            Map.entry("customer_priority_query", CUSTOMER_READ),
            Map.entry("customer_purchase_history", CUSTOMER_READ),
            Map.entry("production_batch_count", PRODUCTION_READ),
            Map.entry("production_plan_open_list", PRODUCTION_READ),
            Map.entry("material_catalog_search", MATERIAL_READ),
            Map.entry("batch_full_trace", SHIPMENT_READ),
            Map.entry("batch_trace_by_customer_date", SHIPMENT_READ),
            Map.entry("indicator_alert", ANALYTICS_READ),
            Map.entry("indicator_comparison", ANALYTICS_READ),
            Map.entry("lineage_query", PRODUCTION_READ));


    /** 读工具权限声明。toolPermissions 任一满足即可调用 (空 = 只声明字段, 工具级不另设门槛)。 */
    public record ToolReadPermission(Set<String> toolPermissions, Set<SensitiveField> fields) {
        public ToolReadPermission {
            toolPermissions = Set.copyOf(toolPermissions);
            fields = fields.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(fields));
        }
    }

    /**
     * 字段级声明。键 = 工具名。B365: report_finance 含应收/应付/预收、收入、成本 (见 ReportFinanceTool 注释)。
     */
    static final Map<String, Set<SensitiveField>> FIELD_DECLARATIONS = Map.ofEntries(
            Map.entry("report_finance", EnumSet.of(SensitiveField.RECEIVABLE, SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("finance_stats", EnumSet.of(SensitiveField.RECEIVABLE, SensitiveField.AMOUNT)),
            Map.entry("accounts_receivable_aging", EnumSet.of(SensitiveField.RECEIVABLE)),
            Map.entry("income_statement_query", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("balance_sheet_query", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("cashflow_statement_query", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("report_kpi", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("report_sku_gross_margin", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("report_sales_margin_summary", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("report_shipped_gross_profit", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("report_cost_query", EnumSet.of(SensitiveField.COST)),
            Map.entry("report_cost_variance", EnumSet.of(SensitiveField.COST)),
            Map.entry("report_trends", EnumSet.of(SensitiveField.COST)),
            Map.entry("report_cost_trend_analysis", EnumSet.of(SensitiveField.COST)),
            Map.entry("report_bom_cost", EnumSet.of(SensitiveField.COST, SensitiveField.UNIT_PRICE)),
            Map.entry("report_bom_cost_rank", EnumSet.of(SensitiveField.COST)),
            Map.entry("purchase_order_list", EnumSet.of(SensitiveField.UNIT_PRICE, SensitiveField.AMOUNT)),
            Map.entry("purchase_order_detail", EnumSet.of(SensitiveField.UNIT_PRICE, SensitiveField.AMOUNT)),
            Map.entry("price_history_query", EnumSet.of(SensitiveField.UNIT_PRICE)),
            Map.entry("supplier_price_comparison", EnumSet.of(SensitiveField.UNIT_PRICE)));

    public static Optional<ToolReadPermission> resolve(ToolExecutor tool) {
        if (tool == null) {
            return Optional.empty();
        }
        Set<String> toolPermissions = new LinkedHashSet<>();
        Set<String> declared = tool.getRequiredPermissions();
        if (declared != null) {
            toolPermissions.addAll(declared);
        }
        toolPermissions.addAll(TOOL_DECLARATIONS.getOrDefault(tool.getToolName(), Set.of()));
        Set<SensitiveField> fields = FIELD_DECLARATIONS.get(tool.getToolName());
        if (toolPermissions.isEmpty() && fields == null && !LOGIN_ONLY_TOOLS.contains(tool.getToolName())) {
            return Optional.empty();
        }
        return Optional.of(new ToolReadPermission(toolPermissions, fields == null ? Set.of() : fields));
    }
}

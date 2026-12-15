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
    // Active authenticated account in the same factory. The first three were decided on 2026-12-07.
    static final Set<String> LOGIN_ONLY_TOOLS = Set.of(
            "approval_pending_query", "trace_batch", "scale_list_devices",
            // Controller reads without a permission code. Module, scope and process-secret checks still apply.
            "approval_config", "report_approval_record", // ApprovalChain
            "alert_active", "alert_by_equipment", "alert_by_level", "alert_diagnose", "alert_list",
            "alert_stats", "alert_triage", "equipment_breakdown_report", // EquipmentAlerts
            "attendance_history", "attendance_status", "attendance_today", // TimeClock self
            "bom_recipe_query", "bom_reverse_query", "bom_version_history", // BomRecipe / ReverseQuery / Version
            "camera_detail", "camera_events", "camera_list", "camera_status", "camera_streams",
            "isapi_smart_capabilities_query", // IsapiDevice / IsapiSmartAnalysis
            "factory_material_requisition_query_pending", "reusable_container_query",
            "material_fifo_recommend", "product_type_query", "production_plan_delivery_warn_query",
            "production_progress_dashboard", "quality_critical_items", "system_ai_value_summary",
            "batch_supervisor_query", "material_batch_supervisor", "material_batch_workers",
            "material_processing_current_step", "material_processing_step", "processing_step_query",
            "processing_batch_detail", "processing_batch_list", "processing_batch_timeline",
            "processing_batch_workers", // Processing
            "process_task_analysis", "process_task_query", "process_task_summary", // WorkProcessTask
            "scale_device_detail", "scale_list_protocols", // ScaleDevice / ScaleProtocol
            "scheduling_list", "report_scheduling_list", // Scheduling.getPlans
            "supplier_active", "supplier_by_category", "supplier_list", "supplier_ranking", "supplier_search",
            "trace_full", "trace_public", "workflow_rule_test", "workflow_variable_test",
            // Static instructions, navigation, current session and capability replies (no business mutation).
            "ccp_monitor_detection", "context_continue", "execute_switch", "navigate_out_of_domain",
            "out_of_domain", "pagination_next", "pagination_previous", "permission_query",
            "profile_edit", "query_retry_last", "report_analyze_equipment", "report_attendance_stats_by_dept",
            "report_equipment_status_by_name", "report_online_staff_count", "scale_calibrate", "scale_troubleshoot",
            "send_wechat_notification", "switch_factory", "system_feedback", "system_go_back", "system_help",
            "system_notification_settings", "system_settings", "trace_code_format", "unsupported_capability",
            "workdesk_role_capabilities", "generic_detail", "home_layout_suggest", "rbac_audit",
            // Metadata, rules and recognition explicitly require no additional tool permission.
            "query_drools_rules", "query_entity_schema", "test_intent_matching", "food_knowledge_query",
            // WorkSession stats, Processing batches, YieldAnalysis.byProcess and MaterialBalance.table.
            "worker_realtime_count", "processing_capacity_today", "report_batch_yield_rank");

    // @RequireRole counterparts. These require the tool's existing role check as well as an active account.
    static final Set<String> ROLE_TOOLS = Set.of("pricing_strategy_list", "pricing_test_calculate",
            "alert_event_query", "notify_log_query", "operation_log_query", "rule_test_evaluate",
            "canvas_product_work_process_draft_preview", "supplier_delivery_eta");
    static final Map<String, Set<String>> TOOL_DECLARATIONS = Map.ofEntries(
            Map.entry("customer_crm_status_query", CUSTOMER_READ),
            Map.entry("customer_price_memory_query", CUSTOMER_READ),
            Map.entry("call_record_followup_pending", CUSTOMER_READ),
            Map.entry("opportunity_stage_alert", CUSTOMER_READ),
            Map.entry("wechat_record_recent_query", CUSTOMER_READ),
            Map.entry("password_reset", Set.of("system:read_write", "hr:read_write")),
            Map.entry("sop_analyze_complexity", Set.of("production:read_write")),
            Map.entry("sop_parse_document", Set.of("production:read_write")),
            Map.entry("indicator_query", ANALYTICS_READ),
            Map.entry("material_disposal_recommendation", MATERIAL_READ),
            Map.entry("receive_quality_check_today", Set.of("warehouse:read_write", "warehouse:read",
                    "inventory:read_write", "inventory:read", "production:read_write", "production:read")),
            Map.entry("dahua_device_discovery", Set.of("system:read_write", "equipment:read_write")),
            Map.entry("scale_test_parse", Set.of("equipment:read_write")),
            Map.entry("scheduling_rush_order_impact", Set.of("scheduling:read_write", "production:read_write")),
            Map.entry("recall_loss_estimate", Set.of("quality:read", "quality:read_write")),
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
            Map.entry("purchase_order_list", EnumSet.of(SensitiveField.UNIT_PRICE)),
            Map.entry("purchase_order_detail", EnumSet.of(SensitiveField.UNIT_PRICE)),
            Map.entry("supplier_price_alert", EnumSet.of(SensitiveField.UNIT_PRICE)),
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
        if (toolPermissions.isEmpty() && fields == null && !LOGIN_ONLY_TOOLS.contains(tool.getToolName())
                && !ROLE_TOOLS.contains(tool.getToolName())) {
            return Optional.empty();
        }
        return Optional.of(new ToolReadPermission(toolPermissions, fields == null ? Set.of() : fields));
    }
}

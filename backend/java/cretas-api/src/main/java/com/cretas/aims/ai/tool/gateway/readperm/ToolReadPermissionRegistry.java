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
            Map.entry("accounts_receivable_aging", EnumSet.of(SensitiveField.RECEIVABLE, SensitiveField.AMOUNT)),
            Map.entry("income_statement_query", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("balance_sheet_query", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST, SensitiveField.RECEIVABLE)),
            Map.entry("cashflow_statement_query", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("report_kpi", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("report_sku_gross_margin", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST, SensitiveField.UNIT_PRICE)),
            Map.entry("report_sales_margin_summary", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("report_shipped_gross_profit", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("report_cost_query", EnumSet.of(SensitiveField.COST, SensitiveField.AMOUNT, SensitiveField.UNIT_PRICE)),
            Map.entry("report_cost_variance", EnumSet.of(SensitiveField.COST)),
            Map.entry("report_trends", EnumSet.of(SensitiveField.COST)),
            Map.entry("report_cost_trend_analysis", EnumSet.of(SensitiveField.COST)),
            Map.entry("report_bom_cost", EnumSet.of(SensitiveField.COST, SensitiveField.UNIT_PRICE, SensitiveField.AMOUNT)),
            Map.entry("report_bom_cost_rank", EnumSet.of(SensitiveField.COST, SensitiveField.AMOUNT, SensitiveField.UNIT_PRICE)),
            Map.entry("purchase_order_list", EnumSet.of(SensitiveField.UNIT_PRICE)),
            Map.entry("purchase_order_detail", EnumSet.of(SensitiveField.UNIT_PRICE)),
            Map.entry("supplier_price_alert", EnumSet.of(SensitiveField.UNIT_PRICE)),
            Map.entry("price_history_query", EnumSet.of(SensitiveField.UNIT_PRICE, SensitiveField.AMOUNT)),
            Map.entry("account_query", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.RECEIVABLE)),
            Map.entry("account_tree_lookup", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.RECEIVABLE)),
            Map.entry("additive_bom_compliance_check", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("additive_compliance_check", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("additive_compliance_check_quality", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("alert_active", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("alert_by_equipment", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("alert_by_level", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("alert_event_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("alert_triage", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("approval_config", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("camera_events", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("camera_list", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("camera_status", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("cold_chain_alert_active", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("commission_pending_total", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("customer_price_memory_query", EnumSet.of(SensitiveField.UNIT_PRICE)),
            Map.entry("customer_purchase_history", EnumSet.of(SensitiveField.UNIT_PRICE, SensitiveField.AMOUNT)),
            Map.entry("customer_revenue_trend", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("dictionary_list", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("efficiency_comparison", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("employee_work_location_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("equipment_breakdown_report", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("equipment_cold_chain", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("equipment_health_diagnosis", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("equipment_search_by_name", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("equipment_stats", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("expense_request_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("factory_material_requisition_query_pending", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("finance_dupont", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("finance_invoice_status", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("finance_liquidity", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("finance_roa", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("finance_roe", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("finance_solvency", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("food_sample_trace", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("haccp_status_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("indicator_alert", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("ingredient_nutrition_fact_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("leave_request_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("material_batch_supervisor", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("material_batch_wip_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("material_batch_workers", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("material_catalog_search", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("material_expired_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("material_expiring_alert", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("material_fifo_recommend", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("material_low_stock_alert", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("material_processing_current_step", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("material_processing_step", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("material_stock_summary", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("material_today_receiving_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("notify_log_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("nutrition_label_lookup", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("operation_log_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("opportunity_funnel_stats", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("opportunity_stage_alert", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("order_list", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("order_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("order_today", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("overtime_request_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("pricing_strategy_list", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("pricing_test_calculate", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.UNIT_PRICE)),
            Map.entry("process_task_analysis", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("process_task_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("process_task_summary", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("processing_batch_detail", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST, SensitiveField.UNIT_PRICE)),
            Map.entry("processing_batch_workers", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("processing_capacity_today", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("production_demand_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("production_plan_delivery_warn_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("production_plan_open_list", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("purchase_order_period_summary", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("purchase_statistics", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("quality_check_summary", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("quality_defect_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("quality_record_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("quality_return_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("quality_stats_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("query_drools_rules", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("query_employee_profile", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("query_online_staff_count", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("query_transport_line", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("recall_loss_estimate", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("reminder_query_mine", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("report_approval_record", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("report_finance_ratio", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("report_labor_cost_share", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("report_mrp_calculation", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("report_production", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("report_scheduling_list", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("return_order_list", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("reusable_container_query", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.RECEIVABLE)),
            Map.entry("sales_forecast_7day", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("sample_to_bom", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("scale_list_protocols", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("scheduling_list", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("shipment_by_customer", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.UNIT_PRICE)),
            Map.entry("shipment_query", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.UNIT_PRICE)),
            Map.entry("shipment_stats_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("shortage_analyze", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("sop_parse_document", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("source_individual_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("ssop_execution_today", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("ssop_monthly_audit_report", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("ssop_production_gate_check", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("stock_alert", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("supplier_delivery_eta", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("supplier_qualification_lookup", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("supplier_qualification_query_expiring", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("supply_impact_query", EnumSet.of(SensitiveField.COST, SensitiveField.UNIT_PRICE)),
            Map.entry("system_ai_value_summary", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("test_intent_matching", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("wage_cost_summary", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("workdesk_role_capabilities", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("workreport_daily_summary", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("workreport_hours", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("workreport_progress", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("payment_status", EnumSet.of(SensitiveField.RECEIVABLE, SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("report_payment_status", EnumSet.of(SensitiveField.RECEIVABLE, SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("report_sheet_gross_profit", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("report_sales", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("sales_report", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("report_dashboard_overview", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("my_wage_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("wage_policy_query", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("report_benefit_overview", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("return_order_detail", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.UNIT_PRICE)),
            Map.entry("return_order_statistics", EnumSet.of(SensitiveField.AMOUNT)),
            Map.entry("smartbi_factory_analysis", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("report_inventory", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.COST)),
            Map.entry("customer_stats", EnumSet.of(SensitiveField.AMOUNT, SensitiveField.RECEIVABLE)),
            Map.entry("supplier_price_comparison", EnumSet.of(SensitiveField.UNIT_PRICE)));

    // Tools whose access codes live only on the executor. This list never grants admission.
    private static final Set<String> SELF_DECLARED_NON_MONEY = Set.of(
            "abaca_weight_summary", "additive_smart_match", "approval_record_query",
            "attendance_anomaly", "attendance_department", "attendance_monthly",
            "attendance_stats", "attendance_stats_by_dept", "batch_consumption_query",
            "canvas_product_work_process_recommend", "cold_chain_query", "cold_chain_temp_query",
            "customer_active", "customer_quality_standard", "customer_search",
            "customer_tracking_recent_query", "equipment_analyze", "equipment_ccp_monitor",
            "equipment_detail", "equipment_list", "equipment_maintenance",
            "equipment_status_query", "finished_goods_receipt_status", "food_sample_query_pending_dispose",
            "gate_diagnose_batch", "haccp_checkpoint_review", "inventory_inbound_summary",
            "leave_balance_query", "material_batch_query", "material_pending_quantity",
            "material_rejection_reason", "online_staff_count", "period_status_query",
            "permission_audit", "production_line_output_rank", "quality_check_query",
            "quality_disposition_evaluate", "report_ai_quality", "report_anomaly",
            "report_efficiency", "report_oee", "report_production_weekly_comparison",
            "report_quality", "report_workshop_daily", "shipment_by_date",
            "shipment_pending_today", "supplier_can_order_check", "system_finding_action_plan",
            "transfer_detail", "transfer_list", "transfer_statistics",
            "workreport_checkin");

    static boolean registeredNonMoney(String name) {
        return !FIELD_DECLARATIONS.containsKey(name) && (LOGIN_ONLY_TOOLS.contains(name)
                || ROLE_TOOLS.contains(name) || TOOL_DECLARATIONS.containsKey(name)
                || SELF_DECLARED_NON_MONEY.contains(name));
    }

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

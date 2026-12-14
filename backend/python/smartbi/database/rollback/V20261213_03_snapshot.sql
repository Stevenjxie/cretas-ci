-- BEFORE V20261213_03, use the SmartBI migration login and search_path.
-- Keep the output outside Git. Verify BEGIN/COMMIT and target schema before rollout.
-- file="rollback-V20261213_03-$(date +%Y%m%d-%H%M%S).sql"
-- psql -XAtq -v ON_ERROR_STOP=1 -d smartbi_prod_db -f V20261213_03_snapshot.sql -o "$file"
-- If smoke testing fails, replay that file with the same login and search_path:
-- psql -X -v ON_ERROR_STOP=1 -d smartbi_prod_db -f "$file"
WITH targets AS (
    SELECT c.oid, c.relname AS tbl, format('%I.%I', n.nspname, c.relname) AS qualified
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = current_schema() AND c.relname IN (
        'smart_bi_pg_excel_uploads',
        'smart_bi_pg_analysis_results',
        'smart_bi_llm_fallback_log',
        'restaurant_reviews',
        'restaurant_review_sources',
        'worker_trajectory',
        'worker_daily_efficiency',
        'worker_tracking_features',
        'smart_bi_finance_data',
        'client_requirement_companies',
        'efficiency_cost_records',
        'restaurant_monthly_purchases',
        'restaurant_sku_forms',
        'smart_bi_dashboard_layouts',
        'smart_bi_dynamic_data',
        'smart_bi_pg_upload_aggregate_cache',
        'smart_bi_query_templates',
        'smart_bi_shared_links',
        'smart_bi_llm_usage',
        'camera_scene_understanding',
        'camera_topology',
        'scene_change_history',
        'recording_analysis_tasks',
        'smart_bi_learning_candidates',
        'smart_bi_llm_egress_audit',
        'dim_store_review_alias',
        'dim_canonical_dish',
        'gold_read_cache',
        'restaurant_value_snapshots',
        'restaurant_value_notifications_log',
        'ai_promoted_routes',
        'restaurant_plan_alert_rules',
        'external_benchmark_observation',
        'platform_sync_cursor',
        'platform_store_map',
        'platform_ingest_dead_letter',
        'smart_bi_chat_session',
        'smart_bi_llm_answer_cache'
    )
), originals AS (
    SELECT t.*, p.polname,
           CASE p.polcmd WHEN 'r' THEN 'SELECT' WHEN 'a' THEN 'INSERT'
                WHEN 'w' THEN 'UPDATE' WHEN 'd' THEN 'DELETE' WHEN '*' THEN 'ALL' END AS cmd,
           CASE WHEN p.polpermissive THEN 'PERMISSIVE' ELSE 'RESTRICTIVE' END AS mode,
           (SELECT string_agg(CASE WHEN role_id = 0 THEN 'PUBLIC'
                                   ELSE quote_ident(pg_get_userbyid(role_id)) END, ', ' ORDER BY ord)
            FROM unnest(p.polroles) WITH ORDINALITY AS roles(role_id, ord)) AS grantees,
           pg_get_expr(p.polqual, p.polrelid) AS predicate,
           pg_get_expr(p.polwithcheck, p.polrelid) AS check_expr
    FROM targets t JOIN pg_policy p ON p.polrelid = t.oid
    WHERE p.polname IN ('tenant_select', 'tenant_insert', 'tenant_update', 'tenant_delete',
                        'tenant_select_egress', 'tenant_insert_egress', 'tenant_isolation',
                        'rls_value_snapshot_tenant', 'rls_value_notif_tenant',
                        'external_benchmark_read_global_or_tenant',
                        tbl || '_read', tbl || '_select', tbl || '_insert', tbl || '_update', tbl || '_delete')
       OR (tbl IN ('gold_read_cache', 'smart_bi_chat_session', 'smart_bi_llm_answer_cache')
           AND p.polname = 'allow_prune_expired')
       OR (tbl = 'external_benchmark_observation' AND p.polname = 'external_benchmark_public_read')
), statements AS (
    SELECT tbl, polname,
           -- ALTER cannot clear an expression added by _03. Recreate those
           -- policies too, preserving implicit WITH CHECK and absent USING.
           CASE WHEN polname IN ('allow_prune_expired', 'external_benchmark_public_read')
                     OR (cmd <> 'INSERT' AND predicate IS NULL)
                     OR (cmd IN ('INSERT', 'UPDATE', 'ALL') AND check_expr IS NULL)
                THEN format(E'DROP POLICY IF EXISTS %I ON %s;\nCREATE POLICY %I ON %s AS %s FOR %s TO %s',
                            polname, qualified, polname, qualified, mode, cmd, grantees)
                ELSE format('ALTER POLICY %I ON %s', polname, qualified)
           END ||
           CASE WHEN predicate IS NOT NULL THEN format(' USING (%s)', predicate) ELSE '' END ||
           CASE WHEN check_expr IS NOT NULL THEN format(' WITH CHECK (%s)', check_expr) ELSE '' END ||
           ';' AS ddl
    FROM originals
    UNION ALL
    SELECT tbl, 'external_benchmark_public_read',
           format('DROP POLICY IF EXISTS external_benchmark_public_read ON %s;', qualified)
    FROM targets t
    WHERE tbl = 'external_benchmark_observation'
      AND NOT EXISTS (SELECT FROM originals o WHERE o.oid = t.oid AND polname = 'external_benchmark_public_read')
)
SELECT E'BEGIN;\n' || coalesce(string_agg(ddl, E'\n' ORDER BY tbl, polname), '') || E'\nCOMMIT;'
FROM statements;

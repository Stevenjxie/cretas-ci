-- B655: empty, unset and idle pool sessions have no tenant privileges.
-- A verified platform operation binds __platform__ explicitly. Keep each
-- policy's command so tables without UPDATE or DELETE stay that way.
DO $rls$
DECLARE
    scoped CONSTANT text := $$(
        (current_setting('app.factory_id', true) = '__platform__'
         AND current_setting('app.smartbi_platform_scope', true) = 'on')
        OR (
            current_setting('app.factory_id', true) NOT IN ('', '__internal__', 'PLATFORM')
            AND factory_id = current_setting('app.factory_id', true)
        )
    )$$;
    target text;
BEGIN
    FOREACH target IN ARRAY ARRAY[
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
        'recording_analysis_tasks'
    ] LOOP
        EXECUTE format('ALTER POLICY tenant_select ON %I USING (%s)', target, scoped);
        EXECUTE format('ALTER POLICY tenant_insert ON %I WITH CHECK (%s)', target, scoped);
        EXECUTE format('ALTER POLICY tenant_update ON %I USING (%s) WITH CHECK (%s)', target, scoped, scoped);
        -- DELETE on these tables has always required the owning factory.
        EXECUTE format(
            'ALTER POLICY tenant_delete ON %I USING (
                current_setting(''app.factory_id'', true) NOT IN ('''', ''__internal__'', ''PLATFORM'', ''__platform__'')
                AND factory_id = current_setting(''app.factory_id'', true)
            )', target);
    END LOOP;

    EXECUTE format('ALTER POLICY tenant_select_egress ON smart_bi_llm_egress_audit USING (%s)', scoped);
    EXECUTE format('ALTER POLICY tenant_insert_egress ON smart_bi_llm_egress_audit WITH CHECK (%s)', scoped);
    EXECUTE format('ALTER POLICY tenant_select ON smart_bi_field_mapping_candidates USING (%s)', scoped);
    EXECUTE format('ALTER POLICY tenant_insert ON smart_bi_field_mapping_candidates WITH CHECK (%s)', scoped);
    EXECUTE format('ALTER POLICY tenant_update ON smart_bi_field_mapping_candidates USING (%s) WITH CHECK (%s)', scoped, scoped);

    FOREACH target IN ARRAY ARRAY[
        'dim_store_review_alias',
        'dim_canonical_dish',
        'gold_read_cache'
    ] LOOP
        EXECUTE format('ALTER POLICY tenant_isolation ON %I USING (%s) WITH CHECK (%s)', target, scoped, scoped);
    END LOOP;
    EXECUTE format('ALTER POLICY rls_value_snapshot_tenant ON restaurant_value_snapshots USING (%s) WITH CHECK (%s)', scoped, scoped);
    EXECUTE format('ALTER POLICY rls_value_notif_tenant ON restaurant_value_notifications_log USING (%s) WITH CHECK (%s)', scoped, scoped);

    -- The dedicated pruner now binds its scope in its DELETE transaction.
    DROP POLICY allow_prune_expired ON gold_read_cache;
END
$rls$;

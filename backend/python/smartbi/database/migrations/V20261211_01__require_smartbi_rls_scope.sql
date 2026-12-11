-- B655: empty, unset and idle pool sessions have no tenant privileges.
-- A verified platform operation binds __platform__ explicitly. Keep each
-- policy's command so tables without UPDATE or DELETE stay that way.
DO $rls$
DECLARE
    factory_only CONSTANT text := $$(lower(btrim(current_setting('app.factory_id', true)))
        NOT IN ('', '__internal__', 'platform', '__platform__')
        AND factory_id = current_setting('app.factory_id', true))$$;
    platform CONSTANT text := $$(current_setting('app.factory_id', true) = '__platform__'
        AND current_setting('app.smartbi_platform_scope', true) = 'on')$$;
    scoped CONSTANT text := format('(%s OR %s)', platform, factory_only);
    target text;
    relation regclass;
    entry record;
    rule text;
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
    ] LOOP
        relation := to_regclass(format('%I.%I', current_schema(), target));
        IF relation IS NULL THEN
            CONTINUE;
        END IF;

        -- Match the deployed policy names and keep their command and roles.
        FOR entry IN
            SELECT policyname, cmd FROM pg_policies
            WHERE schemaname = current_schema() AND tablename = target
              AND (policyname IN ('tenant_select', 'tenant_insert', 'tenant_update', 'tenant_delete',
                                  'tenant_select_egress', 'tenant_insert_egress', 'tenant_isolation',
                                  'rls_value_snapshot_tenant', 'rls_value_notif_tenant',
                                  'external_benchmark_read_global_or_tenant')
                   OR policyname IN (target || '_read', target || '_select', target || '_insert',
                                     target || '_update', target || '_delete'))
        LOOP
            rule := scoped;
            IF target = 'ai_promoted_routes' THEN
                rule := format('(%s OR (scope <> ''global'' AND %s))', platform,
                               replace(factory_only, 'AND factory_id =', 'AND scope ='));
                IF entry.cmd = 'SELECT' THEN
                    rule := format('(scope = ''global'' OR %s)', rule);
                END IF;
            ELSIF target = 'external_benchmark_observation' THEN
                rule := format('(%s OR (factory_id <> ''GLOBAL'' AND %s))', platform, factory_only);
            ELSIF entry.policyname = 'tenant_delete' THEN
                -- These DELETE policies previously required the owning factory.
                rule := factory_only;
            ELSIF target IN ('smart_bi_chat_session', 'smart_bi_llm_answer_cache') THEN
                -- The ordinary policy still allows owner access. The platform
                -- pruner can only see and delete expired rows.
                rule := format('(%s OR (%s AND expires_at < now()))', factory_only, platform);
            END IF;

            IF entry.cmd IN ('SELECT', 'DELETE') THEN
                EXECUTE format('ALTER POLICY %I ON %s USING (%s)', entry.policyname, relation, rule);
            ELSIF entry.cmd = 'INSERT' THEN
                EXECUTE format('ALTER POLICY %I ON %s WITH CHECK (%s)', entry.policyname, relation, rule);
            ELSIF target IN ('smart_bi_chat_session', 'smart_bi_llm_answer_cache') THEN
                EXECUTE format('ALTER POLICY %I ON %s USING (%s) WITH CHECK (%s)',
                               entry.policyname, relation, rule, factory_only);
            ELSE
                EXECUTE format('ALTER POLICY %I ON %s USING (%s) WITH CHECK (%s)',
                               entry.policyname, relation, rule, rule);
            END IF;
        END LOOP;

        IF target = 'external_benchmark_observation' THEN
            -- Public benchmark rows stay visible. Only the scoped ALL policy
            -- can authorize a write, including a DELETE of a public row.
            EXECUTE format('DROP POLICY IF EXISTS external_benchmark_public_read ON %s', relation);
            EXECUTE format('CREATE POLICY external_benchmark_public_read ON %s FOR SELECT USING (factory_id = ''GLOBAL'')',
                           relation);
        END IF;
        IF target IN ('gold_read_cache', 'smart_bi_chat_session', 'smart_bi_llm_answer_cache') THEN
            EXECUTE format('DROP POLICY IF EXISTS allow_prune_expired ON %s', relation);
        END IF;
    END LOOP;
END
$rls$;

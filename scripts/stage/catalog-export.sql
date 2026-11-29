-- Capture only platform configuration from cretas_prod_db in one snapshot.
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '30s';
WITH intents AS (
    SELECT id, intent_code, intent_name, intent_category, business_type,
           sensitivity_level, required_roles, required_permission, quota_cost,
           cache_ttl_minutes, requires_approval, keywords, negative_keywords,
           negative_keyword_penalty, description, example_queries, negative_examples,
           tool_name, max_tokens, is_active, priority, chart_type, required_entities,
           confidence_boost, config_version, semantic_domain, semantic_action,
           semantic_object, semantic_path, embedding
    FROM public.ai_intent_configs
    WHERE coalesce(factory_id, '') = '' AND is_active AND deleted_at IS NULL
), examples AS (
    SELECT e.intent_code, e.example_text, e.embedding, e.source
    FROM public.ai_intent_examples e JOIN intents i USING (intent_code)
    WHERE e.source IN ('SIM_GEN_20261003', 'REWRITE_MOCKREST_20261029')
), phrases AS (
    -- Keep the runtime lookup fields. Do not export reviewer or teacher history.
    SELECT factory_id, business_type, normalized_text, sample_text, intent_code, status, source
    FROM public.ai_intent_phrase_registry
    WHERE factory_id IN ('', 'GLOBAL') AND status = 'APPROVED'
), lexicon AS (
    SELECT factory_id, entity_type, alias, source
    FROM public.ai_entity_lexicon
    WHERE factory_id IN ('', 'GLOBAL')
)
SELECT jsonb_build_object(
    'format', 1,
    'source', 'cretas_prod_db',
    'flyway', (SELECT version FROM public.flyway_schema_history
               WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1),
    'counts', jsonb_build_object(
        'active', (SELECT count(*) FROM intents),
        'descriptionVectors', (SELECT count(embedding) FROM intents),
        'examples', (SELECT count(*) FROM examples),
        'exampleVectors', (SELECT count(embedding) FROM examples),
        'approvedPhrases', (SELECT count(*) FROM phrases),
        'lexicon', (SELECT count(*) FROM lexicon)
    ),
    'intents', COALESCE((SELECT jsonb_agg(to_jsonb(i) ORDER BY intent_code) FROM intents i), '[]'),
    'examples', COALESCE((SELECT jsonb_agg(to_jsonb(e) ORDER BY intent_code, example_text) FROM examples e), '[]'),
    'phrases', COALESCE((SELECT jsonb_agg(to_jsonb(p) ORDER BY factory_id, business_type, normalized_text) FROM phrases p), '[]'),
    'lexicon', COALESCE((SELECT jsonb_agg(to_jsonb(l) ORDER BY factory_id, entity_type, alias) FROM lexicon l), '[]')
);
ROLLBACK;

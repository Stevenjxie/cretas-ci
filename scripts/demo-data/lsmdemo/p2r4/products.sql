\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT current_database() = 'cretas_prod_db' AS app_db \gset
\if :app_db
\else
    SELECT 1 / 0;
\endif

SELECT jsonb_build_object('kind', 'product', 'id', p.id, 'name', p.name, 'unit', p.unit,
    'spec', p.specification, 'package', p.package_spec, 'code', p.code,
    'stable_fields', md5((to_jsonb(p) - ARRAY['name','updated_at'])::text),
    'empty_spec_as_null', CASE WHEN p.product_category = 'SEMI_FINISHED' AND p.specification = ''
        THEN md5(jsonb_set(to_jsonb(p) - ARRAY['name','updated_at'], '{specification}', 'null'::jsonb)::text) END)
FROM public.product_types p
WHERE p.factory_id = 'LSMDEMO' AND p.deleted_at IS NULL
ORDER BY p.id;

SELECT format(
    'SELECT jsonb_build_object(''kind'', ''snapshot'', ''table'', %L, ''field'', %L, '
    '''size'', count(*), ''hash'', md5(string_agg(id::text || '':'' || %I::text, E''\n'' ORDER BY id))) '
    'FROM public.%I WHERE factory_id = ''LSMDEMO'' AND %I LIKE ''演示·%%''',
    c.table_name, c.column_name, c.column_name, c.table_name, c.column_name)
FROM information_schema.columns c WHERE c.table_schema = 'public'
    AND c.column_name IN ('product_name', 'product_name_snapshot', 'item_name')
    AND c.table_name <> 'product_types'
    AND EXISTS (SELECT 1 FROM information_schema.columns f WHERE f.table_schema = 'public'
                AND f.table_name = c.table_name AND f.column_name = 'factory_id')
    AND EXISTS (SELECT 1 FROM information_schema.columns i WHERE i.table_schema = 'public'
                AND i.table_name = c.table_name AND i.column_name = 'id')
ORDER BY c.table_name, c.column_name
\gexec

SELECT jsonb_build_object('kind', 'pilot_duplicate', 'id', id, 'number', plan_number, 'status', status,
                          'notes_hash', md5(p.notes))
FROM public.production_plans p
WHERE factory_id = 'LSMDEMO' AND status = 'CANCELLED' AND notes LIKE '%pilot-duplicate%'
ORDER BY id;
ROLLBACK;

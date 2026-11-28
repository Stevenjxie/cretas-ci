BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT jsonb_build_object(
    'local', (SELECT jsonb_agg(jsonb_build_object(
        'id', p.id, 'name', p.process_name, 'category', p.process_category,
        'active', p.is_active, 'live', p.deleted_at IS NULL, 'version', p.lock_version,
        'yield_min', p.standard_yield_min::text, 'yield_max', p.standard_yield_max::text,
        'api_blocked', coalesce(p.standard_yield_min = p.standard_yield_max, false),
        'protected', md5((to_jsonb(p) - ARRAY['process_name', 'updated_at', 'lock_version'])::text))
        ORDER BY p.id)
        FROM public.work_processes p WHERE p.factory_id = 'LSMDEMO'),
    'outside', (SELECT jsonb_agg(to_jsonb(control) ORDER BY control.factory_id)
        FROM (SELECT p.factory_id, count(*) AS rows,
                     md5(string_agg(md5(to_jsonb(p)::text), '' ORDER BY p.id)) AS fingerprint
              FROM public.work_processes p WHERE p.factory_id IS DISTINCT FROM 'LSMDEMO'
              GROUP BY p.factory_id) control));
ROLLBACK;

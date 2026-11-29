BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT jsonb_build_object(
    'table', c.relname,
    'kind', c.relkind,
    'columns', (SELECT jsonb_object_agg(a.attname, a.atttypid::regtype::text)
                FROM pg_attribute a
                WHERE a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped),
    'parents', (SELECT coalesce(jsonb_agg(jsonb_build_object(
                        'table', p.relname, 'pairs', (SELECT jsonb_agg(jsonb_build_array(sa.attname, pa.attname)
                                                                    ORDER BY k.ord)
                            FROM unnest(f.conkey, f.confkey) WITH ORDINALITY k(src, dst, ord)
                            JOIN pg_attribute sa ON sa.attrelid = c.oid AND sa.attnum = k.src
                            JOIN pg_attribute pa ON pa.attrelid = p.oid AND pa.attnum = k.dst))
                        ORDER BY f.conname), '[]'::jsonb)
                FROM pg_constraint f JOIN pg_class p ON p.oid = f.confrelid
                WHERE f.conrelid = c.oid AND f.contype = 'f' AND f.conparentid = 0
                  AND p.relnamespace = c.relnamespace),
    'update_triggers', (SELECT coalesce(jsonb_agg(pg_get_triggerdef(t.oid) ORDER BY t.tgname), '[]'::jsonb)
                        FROM pg_trigger t WHERE t.tgrelid = c.oid AND NOT t.tgisinternal
                          AND t.tgenabled <> 'D' AND t.tgtype & 16 <> 0)
)
FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p', 'v', 'm') AND NOT c.relispartition
ORDER BY c.relname;
ROLLBACK;

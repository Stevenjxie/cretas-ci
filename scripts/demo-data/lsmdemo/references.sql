\set ON_ERROR_STOP on
BEGIN READ ONLY;
SET LOCAL statement_timeout = '45s';
SET LOCAL search_path = pg_catalog, pg_temp;
\pset format csv
\pset footer off

-- Report only relation names and counts. The source side is the exact tenant
-- snapshot, including soft-deleted rows. MATCH SIMPLE ignores partial NULLs.
WITH probes AS (
    SELECT c.relname AS child, p.relname AS parent, fk.conname,
           string_agg(format('p.%I = s.%I', pa.attname, ca.attname), ' AND ' ORDER BY k.i) AS join_predicate,
           string_agg(format('s.%I IS NOT NULL', ca.attname), ' AND ' ORDER BY k.i) AS not_null
    FROM pg_constraint fk
    JOIN pg_class c ON c.oid = fk.conrelid
    JOIN pg_class p ON p.oid = fk.confrelid
    JOIN lsmdemo_rebuild_20261127._snapshot_manifest m ON m.source_table = c.relname AND m.rows > 0
    CROSS JOIN LATERAL unnest(fk.conkey, fk.confkey) WITH ORDINALITY k(ck, pk, i)
    JOIN pg_attribute ca ON ca.attrelid = fk.conrelid AND ca.attnum = k.ck
    JOIN pg_attribute pa ON pa.attrelid = fk.confrelid AND pa.attnum = k.pk
    WHERE fk.contype = 'f' AND c.relnamespace = 'public'::regnamespace
      AND p.relnamespace = 'public'::regnamespace
    GROUP BY c.relname, p.relname, fk.conname
)
SELECT 'SELECT * FROM (' ||
       string_agg(format(
           'SELECT %L AS child, %L AS constraint_name, %L AS parent, count(*) AS missing
            FROM lsmdemo_rebuild_20261127.%I s WHERE (%s)
              AND NOT EXISTS (SELECT 1 FROM public.%I p WHERE %s)',
           child, conname, parent, child, not_null, parent, join_predicate),
           ' UNION ALL ' ORDER BY child, conname)
       || ') refs WHERE missing > 0 ORDER BY child, constraint_name'
FROM probes
\gexec
ROLLBACK;

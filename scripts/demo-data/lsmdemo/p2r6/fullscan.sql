\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '20s';

-- Same match as the organizer's UNION scan. Discover the columns again on every
-- run so a table or column absent from the original snapshot cannot escape the gate.
WITH columns AS (
    SELECT c.table_name, c.column_name, t.table_type
    FROM information_schema.columns c
    JOIN information_schema.tables t USING (table_catalog, table_schema, table_name)
    WHERE c.table_schema = 'public' AND t.table_type IN ('BASE TABLE', 'VIEW')
      AND c.data_type IN ('text', 'character varying', 'character')
      AND EXISTS (SELECT 1 FROM information_schema.columns owner
                  WHERE owner.table_schema = c.table_schema AND owner.table_name = c.table_name
                    AND owner.column_name = 'factory_id')
)
SELECT format('SELECT jsonb_build_object(''table'', %L, ''table_type'', %L, ''rows'', rows, ''scanned_columns'', %s,
    ''hits'', COALESCE((SELECT jsonb_object_agg(key, value) FROM unnest(ARRAY[%s], counts) hit(key, value)
                       WHERE value > 0), ''{}''::jsonb))
    FROM (SELECT count(*) AS rows, ARRAY[%s] AS counts
          FROM public.%I WHERE factory_id = ''LSMDEMO'') scanned',
    table_name, table_type, count(*), string_agg(format('%L', column_name), ', ' ORDER BY column_name),
    string_agg(format('count(*) FILTER (WHERE %I LIKE %L)', column_name, '%演示·%'),
               ', ' ORDER BY column_name), table_name)
FROM columns GROUP BY table_name, table_type ORDER BY table_name
\gexec
ROLLBACK;

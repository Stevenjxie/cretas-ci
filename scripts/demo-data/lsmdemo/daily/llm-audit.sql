\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT current_database() = 'smartbi_prod_db' AS smartbi_db \gset
\if :smartbi_db
    -- Bounded to one execute window of the daily generator (see run.llm_audit).
    SELECT jsonb_build_object('kind','llm_usage','count',count(*),
        'first',min(ts),'last',max(ts), 'callers',array_agg(DISTINCT caller))
    FROM smart_bi_llm_usage WHERE factory_id = 'LSMDEMO'
      AND ts >= to_timestamp(:'started'::bigint) AND ts <= to_timestamp(:'ended'::bigint);
\else
    SELECT 1 / 0;
\endif
ROLLBACK;

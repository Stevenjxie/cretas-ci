\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL SERIALIZABLE;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '20s';
SELECT current_database() = 'cretas_prod_db' AND EXISTS (
    SELECT 1 FROM public.users WHERE factory_id = 'LSMDEMO' AND id = :'actor'::bigint
      AND is_active AND deleted_at IS NULL AND role_code = 'factory_super_admin'
) AS tenant_ok \gset
\if :tenant_ok
\else
    SELECT 1 / 0;
\endif

CREATE TEMP TABLE p2r4_monthly_overhead ON COMMIT DROP AS
SELECT * FROM (VALUES
    ('生产设备折旧', '设备折旧', 7200.00::numeric, 10),
    ('生产电力与蒸汽', '能源', 4800.00::numeric, 20),
    ('车间清洁与检定', '车间间接费用', 1800.00::numeric, 30)
) AS profiles(name, category, monthly_amount, sort_order);

SELECT jsonb_build_object('kind', 'before', 'count', count(*))
FROM public.bom_overhead_cost_configs WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL;
SELECT NOT EXISTS (
    SELECT 1 FROM public.bom_overhead_cost_configs c JOIN p2r4_monthly_overhead p ON c.name = p.name
    WHERE c.factory_id = 'LSMDEMO' AND c.deleted_at IS NULL
      AND (c.category, c.unit_price, c.price_unit, c.allocation_method, c.allocation_rate, c.is_active)
          IS DISTINCT FROM (p.category, p.monthly_amount, '元/月', 'FIXED', 1::numeric, true)
) AS compatible \gset
\if :compatible
\else
    SELECT 1 / 0;
\endif
\if :apply
    WITH added AS (
        INSERT INTO public.bom_overhead_cost_configs
          (factory_id, name, category, unit_price, price_unit, allocation_method, allocation_rate,
           is_active, sort_order, remark, created_at, updated_at)
        SELECT 'LSMDEMO', p.name, p.category, p.monthly_amount, '元/月', 'FIXED', 1,
               true, p.sort_order, 'LSMDEMO-P2R4 月度制造费用基准', localtimestamp, localtimestamp
        FROM p2r4_monthly_overhead p
        WHERE NOT EXISTS (SELECT 1 FROM public.bom_overhead_cost_configs c
            WHERE c.factory_id = 'LSMDEMO' AND c.name = p.name AND c.deleted_at IS NULL)
        RETURNING id, factory_id
    )
    SELECT jsonb_build_object('kind', 'added', 'ids', coalesce(jsonb_agg(id ORDER BY id), '[]'))
    FROM added WHERE factory_id = 'LSMDEMO';
    SELECT count(*) = 3 AS valid
    FROM public.bom_overhead_cost_configs c JOIN p2r4_monthly_overhead p ON c.name = p.name
    WHERE c.factory_id = 'LSMDEMO' AND c.deleted_at IS NULL AND c.is_active \gset
    \if :valid
        SELECT jsonb_build_object('kind', 'after', 'count', count(*), 'configured',
            jsonb_agg(jsonb_build_object('id', id, 'name', name, 'rate', unit_price, 'unit', price_unit)
                ORDER BY sort_order) FILTER (WHERE remark = 'LSMDEMO-P2R4 月度制造费用基准'))
        FROM public.bom_overhead_cost_configs WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL;
        COMMIT;
    \else
        SELECT 1 / 0;
    \endif
\else
    SELECT jsonb_build_object('kind', 'plan', 'rows', jsonb_agg(to_jsonb(p) ORDER BY sort_order))
    FROM p2r4_monthly_overhead p;
    ROLLBACK;
\endif

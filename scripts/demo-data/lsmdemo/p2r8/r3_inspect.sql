BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '15s';

SELECT jsonb_build_object('table', 'approval_workflow_instances', 'id', t.id::text,
    'old', t.context_json->>'customerName', 'current', c.name, 'source_id', c.id,
    'source_matches', t.module_code = 'SALES_ORDER' AND t.business_entity_id = t.context_json->>'orderId'
        AND s.customer_id = c.id AND jsonb_typeof(t.context_json->'customerName') = 'string'
        AND strpos((t.context_json - 'customerName')::text, '演示·') = 0,
    'digest', encode(sha256(convert_to(to_jsonb(t)::text, 'UTF8')), 'hex'))
FROM ONLY public.approval_workflow_instances t
LEFT JOIN ONLY public.sales_orders s ON s.id = t.business_entity_id AND s.factory_id = 'LSMDEMO'
LEFT JOIN ONLY public.customers c ON c.id = t.context_json->>'customerId'
    AND c.factory_id = 'LSMDEMO' AND c.deleted_at IS NULL
WHERE t.factory_id = 'LSMDEMO' AND strpos(t.context_json::text, '演示·') > 0
ORDER BY t.id;

SELECT jsonb_build_object('table', 'return_order_items', 'id', t.id::text,
    'old', t.item_name, 'current', p.name, 'source_id', p.id,
    'source_matches', p.id IS NOT NULL AND t.material_type_id IS NULL,
    'digest', encode(sha256(convert_to(to_jsonb(t)::text, 'UTF8')), 'hex'))
FROM ONLY public.return_order_items t
JOIN ONLY public.return_orders r ON r.id = t.return_order_id AND r.factory_id = 'LSMDEMO'
LEFT JOIN ONLY public.product_types p ON p.id = t.product_type_id
    AND p.factory_id = 'LSMDEMO' AND p.deleted_at IS NULL
WHERE strpos(t.item_name, '演示·') > 0
ORDER BY t.id;

SELECT jsonb_build_object('table', 'voucher_entries', 'id', t.id::text,
    'old', t.description, 'current', c.name, 'source_id', c.id,
    'source_matches', c.id IS NOT NULL AND v.source_business_type = 'CASH_RECEIPT'
        AND ((t.auxiliary_type = 'CUSTOMER' AND t.auxiliary_entity_id = c.id
                AND strpos(t.description, '冲减应收-') = 1)
            OR (t.auxiliary_type IS NULL AND t.auxiliary_entity_id IS NULL
                AND strpos(t.description, '收款-') = 1)),
    'digest', encode(sha256(convert_to(to_jsonb(t)::text, 'UTF8')), 'hex'))
FROM ONLY public.voucher_entries t
JOIN ONLY public.vouchers v ON v.id = t.voucher_id AND v.factory_id = 'LSMDEMO'
LEFT JOIN ONLY public.ar_ap_transactions a ON a.id = v.source_business_id
    AND a.factory_id = 'LSMDEMO' AND a.counterparty_type = 'CUSTOMER'
LEFT JOIN ONLY public.customers c ON c.id = a.counterparty_id
    AND c.factory_id = 'LSMDEMO' AND c.deleted_at IS NULL
WHERE strpos(t.description, '演示·') > 0
ORDER BY t.id;

ROLLBACK;

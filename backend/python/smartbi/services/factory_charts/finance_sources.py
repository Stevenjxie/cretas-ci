"""Read verified financial facts, preserving accounting and as-of boundaries."""
from datetime import date
from decimal import Decimal, InvalidOperation

import pandas as pd
from smartbi import config
from .engine import Dataset
from .finance_auth import FinanceAccess, permission_unavailable_message
from .sources import dates


CASH_SQL = """
SELECT v.id AS voucher_id, v.voucher_date, e.id AS entry_id,
       e.subject_code, e.debit, e.credit
FROM vouchers v JOIN voucher_entries e ON e.voucher_id=v.id AND e.deleted_at IS NULL
WHERE v.factory_id=$1 AND v.deleted_at IS NULL AND v.status IN ('POSTED','REVERSED')
 AND ($2::date IS NULL OR v.voucher_date >= $2) AND ($3::date IS NULL OR v.voucher_date <= $3)
 AND EXISTS (SELECT 1 FROM voucher_entries ce WHERE ce.voucher_id=v.id AND ce.deleted_at IS NULL
             AND ce.subject_code IN ('1001','1002','1012'))
ORDER BY v.voucher_date,v.id,e.id LIMIT 10001
"""
AR_SQL = """
SELECT id AS "单据ID", counterparty_id AS "客户", outstanding_amount AS "未收金额",
       due_date AS "到期日", CURRENT_DATE AS "截至日", payment_status AS "核销状态", currency_code AS "币种",
       amount AS "原始应收金额", settled_amount AS "已核销金额"
FROM ar_ap_transactions
WHERE factory_id=$1 AND deleted_at IS NULL AND transaction_type='AR_INVOICE'
 AND counterparty_type='CUSTOMER' AND approval_status='APPROVED' AND transaction_date <= CURRENT_DATE
 AND payment_status IN ('UNPAID','PARTIALLY_PAID') AND outstanding_amount>0
ORDER BY id LIMIT 10001
"""
# CREATE logs only exceptions. A newer regeneration replaces the entire list,
# including an empty list. A successful close retry can also fill a missing row.
_PERIODS_AND_SKIPS = """
WITH selected_periods AS (
 SELECT p.id, p.status, (make_date(p.year,p.month,1)+INTERVAL '1 month'-INTERVAL '1 day')::date AS closing_date
 FROM accounting_periods p
 WHERE p.factory_id=$1 AND p.deleted_at IS NULL
 AND ($2::date IS NULL OR make_date(p.year,p.month,1) >= $2)
 AND ($3::date IS NULL OR make_date(p.year,p.month,1) <= $3)
), periods AS (
 SELECT id, closing_date FROM selected_periods WHERE status='CLOSED'
), skips AS (
 SELECT p.id, p.closing_date, item.key AS material, item.value AS reason
 FROM periods p
 CROSS JOIN LATERAL (
    SELECT o.new_value FROM operation_logs o
    WHERE o.factory_id=$1 AND o.module='FINANCE' AND o.entity_type='AccountingPeriod'
      AND o.action IN ('CREATE_INVENTORY_SNAPSHOTS','REGENERATE_INVENTORY_SNAPSHOTS')
      AND o.success AND o.deleted_at IS NULL
      AND o.entity_id=CASE WHEN length(p.id)<=100 THEN p.id
          ELSE 'sha256:' || encode(sha256(convert_to(p.id,'UTF8')),'hex') END
    ORDER BY o.created_at DESC, o.id DESC LIMIT 1
 ) audit
 CROSS JOIN LATERAL jsonb_each_text(audit.new_value->'skippedMaterials') item
 WHERE NOT EXISTS (
    SELECT 1 FROM inventory_ledger_snapshots live
    WHERE live.accounting_period_id=p.id AND live.factory_id=$1 AND live.deleted_at IS NULL
      AND live.snapshot_type='PERIOD_CLOSE' AND live.material_type_id=item.key
 )
)
"""
SKIPS_SQL = _PERIODS_AND_SKIPS + """
SELECT id AS "periodId", material AS "materialId", reason FROM skips
ORDER BY closing_date, material LIMIT 10001
"""
_HISTORY_QUERY = _PERIODS_AND_SKIPS + """
SELECT p.closing_date AS "日期", s.material_type_id AS "原料", s.unit AS "单位", rmt.name AS "原料名称",
       s.customer_closing_qty AS "客供数量", s.closing_qty - s.customer_closing_qty AS "自有数量",
       s.closing_qty AS "库存数量"{amount_column}, NULL::text AS skip_reason,
       'HAS_SNAPSHOT' AS period_status
FROM inventory_ledger_snapshots s JOIN periods p ON p.id=s.accounting_period_id
LEFT JOIN raw_material_types rmt ON rmt.id=s.material_type_id AND rmt.factory_id=s.factory_id
 AND rmt.deleted_at IS NULL
WHERE s.factory_id=$1 AND s.deleted_at IS NULL AND s.snapshot_type='PERIOD_CLOSE'
UNION ALL
SELECT closing_date, material, NULL, NULL, NULL, NULL, NULL{missing_amount}, reason, 'HAS_SNAPSHOT' FROM skips
UNION ALL
SELECT p.closing_date, NULL, NULL, NULL, NULL, NULL, NULL{missing_amount}, NULL,
       CASE WHEN p.status='CLOSED' THEN 'CLOSED_NO_SNAPSHOT' ELSE 'NOT_CLOSED' END
FROM selected_periods p
WHERE NOT EXISTS (SELECT 1 FROM skips WHERE id=p.id)
 AND NOT EXISTS (
    SELECT 1 FROM inventory_ledger_snapshots s
    WHERE s.factory_id=$1 AND s.accounting_period_id=p.id AND s.deleted_at IS NULL
      AND s.snapshot_type='PERIOD_CLOSE' AND p.status='CLOSED'
 )
ORDER BY 1,2,3 LIMIT 10001
"""
HISTORY_SQL = _HISTORY_QUERY.format(amount_column='', missing_amount='')
HISTORY_AMOUNT_SQL = _HISTORY_QUERY.format(
    amount_column=', s.closing_amount AS "期末库存金额"', missing_amount=', NULL')

_SKIP_LABELS = {
    'INVALID_SETTLEMENT_REVERSAL': '结算撤销记录异常',
    'OWNERSHIP_UNRESOLVED': '库存归属未确定',
    'LEGACY_OWNERSHIP_UNKNOWN': '旧库存归属不明',
    'NEGATIVE_OWN_STOCK': '库存余额异常',
}


_PERIOD_LABELS = {
    'zh-CN': {'NOT_CLOSED': '未关账', 'CLOSED_NO_SNAPSHOT': '已关账，无月末库存快照'},
    'en-US': {'NOT_CLOSED': 'Not closed', 'CLOSED_NO_SNAPSHOT': 'Closed, no month-end stock snapshot'},
    'it-IT': {'NOT_CLOSED': 'Periodo non chiuso',
              'CLOSED_NO_SNAPSHOT': 'Periodo chiuso, nessuna istantanea delle scorte di fine mese'},
}


def history_row(record, locale='zh-CN'):
    row = dict(record)
    status = row.pop('period_status', 'HAS_SNAPSHOT')
    if status != 'HAS_SNAPSHOT':
        labels = _PERIOD_LABELS.get(locale, _PERIOD_LABELS['zh-CN'])
        return {'日期': row['日期'], 'period_status': status, '快照状态': labels[status]}
    reason = row.pop('skip_reason', None)
    if reason is not None:
        row['快照状态'] = '未计入：' + _SKIP_LABELS.get(reason, '请核对库存台账')
    elif '客供数量' in row:
        legacy = row['客供数量'] is None
        row['快照状态'] = '旧口径，无法拆分' if legacy else '已拆分，金额仅计自有库存'
        if legacy and '期末库存金额' in row:
            row['期末库存金额'] = None
    return row


async def snapshot_skips(factory_id):
    from .sources import _tenant_rows
    rows = await _tenant_rows(config.get_cretas_pool, factory_id, SKIPS_SQL, [factory_id, None, None])
    if len(rows) > 10000:
        raise ValueError('source limit exceeded')
    return [{**row, 'reason': row['reason'] if row['reason'] in _SKIP_LABELS else 'UNKNOWN'}
            for row in rows]


def _decimal(value):
    try:
        val=Decimal(str(value))
        return val if val.is_finite() else None
    except (InvalidOperation,ValueError):
        return None


def classify(code):
    """Same account-family meaning as CashFlowService; explicit numeric codes only."""
    main=str(code or '').split('.')[0]
    if not main.isdigit() or len(main)!=4:
        return None
    if main in {'2001','2231','2232','2501','2502','2701'} or main.startswith('4'):
        return '筹资活动'
    if main[:2] in {'15','16','17','18'} or main in {'1101','1131','1132'}:
        return '投资活动'
    return '经营活动'


def cash_rows(rows):
    """Attribute only vouchers with a provable single activity and balanced entries.

    No guessed split across different activities. Signed reversal entries keep
    their sign; internal cash transfers with zero net movement are excluded.
    """
    grouped={}
    for row in rows:
        grouped.setdefault(row['voucher_id'],[]).append(dict(row))
    result=[]
    for entries in grouped.values():
        debit=[_decimal(e['debit']) for e in entries]
        credit=[_decimal(e['credit']) for e in entries]
        if any(v is None for v in debit+credit) or abs(sum(debit)-sum(credit))>Decimal('0.01'):
            raise ValueError('unbalanced or incomplete voucher')
        codes=[str(e['subject_code'] or '') for e in entries]
        cash=[i for i,c in enumerate(codes) if c in {'1001','1002','1012'}]
        amount=sum((debit[i]-credit[i] for i in cash),Decimal(0))
        if amount==0:
            continue
        counterpart=[i for i,c in enumerate(codes) if c not in {'1001','1002','1012'} and debit[i]!=credit[i]]
        activities={classify(codes[i]) for i in counterpart}
        if len(activities)!=1 or None in activities:
            raise ValueError('mixed or unknown cash activity requires explicit allocation')
        result.append({'日期':str(entries[0]['voucher_date']), '现金流活动':activities.pop(),
                       '现金流金额':float(amount), '币种':'CNY'})
    return result


_CASH_FLOW_PERMISSION_GAP = {
    'zh-CN': ('现金流', '财务报表金额查看权限'),
    'en-US': ('Cash flow', 'Permission to view financial statement amounts'),
    'it-IT': ('Flusso di cassa', 'Permesso di visualizzare gli importi dei bilanci'),
}

_RECEIVABLES_GAPS = {
    'zh-CN': (
        '应收', '金额指标查看权限', '暂时取不到应收数据，请稍后重试',
        '所选期间应收账龄', '所选期间覆盖今天才可使用当前核销余额；历史或未来截至日需独立余额快照',
    ),
    'en-US': (
        'Receivables', 'Permission to view monetary metrics',
        'Receivables are temporarily unavailable. Please try again later.',
        'Receivables ageing for the selected period',
        'The current outstanding balance can only be used if the selected period includes today. '
        'A separate balance snapshot is required for a past or future as-of date.',
    ),
    'it-IT': (
        'Crediti', 'Permesso di visualizzare gli indicatori monetari',
        'I dati sui crediti sono temporaneamente indisponibili. Riprova più tardi.',
        'Scadenziario dei crediti per il periodo selezionato',
        'Il saldo residuo corrente è utilizzabile solo se il periodo selezionato include la data odierna. '
        'Per una data di riferimento passata o futura serve un’istantanea separata del saldo.',
    ),
}


async def load(factory_id, request, access: FinanceAccess, *, auth_request=None,
               can_view_prices=False, locale='zh-CN'):
    start,end=dates(request)
    datasets,errors,gaps=[],[],[]
    history_sql = HISTORY_AMOUNT_SQL if can_view_prices and access.full_scope else HISTORY_SQL
    specs=[('historical-inventory','已关账期间库存快照',history_sql,[factory_id,start,end])]
    if access.statement_amounts:
        specs.append(('cashflow','已过账现金凭证 · 单一可核对活动分类',CASH_SQL,[factory_id,start,end]))
    else:
        title, permission = _CASH_FLOW_PERMISSION_GAP.get(locale, _CASH_FLOW_PERMISSION_GAP['zh-CN'])
        if access.decision_unavailable:
            gaps.append({'id': 'cashflow.unavailable', 'title': title,
                         'missing': [permission_unavailable_message(locale)]})
        else:
            gaps.append({'id': 'cashflow.permissions', 'title': title, 'missing': [permission]})
    ar_title, ar_permission, ar_unavailable, history_title, history_gap = _RECEIVABLES_GAPS.get(
        locale, _RECEIVABLES_GAPS['zh-CN'])
    from smartbi.services import insight_price_visibility
    if (access.full_scope and auth_request is not None
            and await insight_price_visibility.can_view_insight_prices_for_spec(auth_request, "AR_AP")):
        if (end is None or end>=date.today()) and (start is None or start<=date.today()):
            specs.append(('receivables',f'应收未核销余额 · 截至{date.today()}',AR_SQL,[factory_id]))
        else:
            gaps.append({'id': 'receivables.history', 'title': history_title, 'missing': [history_gap]})
    elif access.decision_unavailable:
        gaps.append({'id': 'finance.unavailable', 'title': ar_title, 'missing': [ar_unavailable]})
    else:
        gaps.append({'id': 'finance.permissions', 'title': ar_title, 'missing': [ar_permission]})
    try:
        pool=await config.get_cretas_pool()
        if pool is None:
            raise RuntimeError('pool unavailable')
    except Exception:
        return [],[{'source':'finance','message':'财务业务来源读取失败，请重试或联系管理员'}],gaps
    for name,title,sql,params in specs:
        try:
            async with pool.acquire() as conn:
                async with conn.transaction():
                    await conn.execute("SELECT set_config('app.factory_id', $1, true)",factory_id)
                    rows=await conn.fetch(sql,*params)
            if len(rows)>10000:
                raise ValueError('source limit exceeded')
            if name=='cashflow':
                rows=cash_rows(rows)
            if name == 'historical-inventory':
                rows = [history_row(row, locale) for row in rows]
            frame=pd.DataFrame([dict(row) for row in rows])
            datasets.append(Dataset(frame,name+' · '+title,currency='CNY'))
        except ValueError:
            gaps.append({'id':name+'.accounting','title':title,'missing':['完整且可对账的来源明细；现金流跨活动分摊、未知科目或超过明细上限须先核对，不静默舍弃']})
        except Exception:
            errors.append({'source':name,'message':'来源读取失败，请重试或联系管理员核对数据服务'})
    gaps.extend([
        {'id':'sales.channel','title':'渠道经营分析','missing':['工厂订单明确的销售渠道；收款方式和客户来源不能代替成交渠道']},
        {'id':'finance.unit-source','title':'业务单元经营分析','missing':['已归属真实部门的收入/成本事实；不按客户或供应商关系猜部门']},
        {'id':'production.oee-source','title':'设备OEE','missing':['设备计划运行、实际运行、理想节拍及同一设备数量/质量分母']},
    ])
    return datasets,errors,gaps

"""Cash-flow permissions through the recommendation and detail HTTP routes."""
import json
from datetime import date
from types import SimpleNamespace

import httpx
import pytest

from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401
from smartbi.services import alert_datasets
from . import captured_sources, finance_auth, finance_sources, operational_sources, ranking
from . import conversation_store, detail_store, sources, trusted_business_sources
from .test_detail_api import app_for, clean_details  # noqa: F401
from .test_detail_cost_guard import _metadata, _pool_getter, _Pool
from .test_operational_sources import FakePool


NET_AMOUNTS = {
    'operatingNetCashFlow': 237.50,
    'investingNetCashFlow': 0,
    'financingNetCashFlow': 0,
    'netIncreaseInCash': 237.50,
}
CASH_FLOW_DTO = {
    'factoryId': 'F006', 'scopeApplied': False, 'scopeLabel': None, 'scopeNote': None,
    'operatingActivities': [], 'investingActivities': [], 'financingActivities': [],
    **NET_AMOUNTS, 'beginningCash': 0, 'endingCash': 237.50,
}
MASKED_CASH_FLOW_DTO = {**CASH_FLOW_DTO, **dict.fromkeys((*NET_AMOUNTS, 'beginningCash', 'endingCash'))}
REAL_CLIENT = httpx.AsyncClient
SHARED_REQUIREMENT = detail_store.finance_requirement_shared
SHARED_PAGE = detail_store.page_shared


@pytest.fixture
def finance_http(monkeypatch):
    from . import conversation
    from .test_native_relative_period import scope_fixture
    monkeypatch.setattr(conversation, "business_scope", scope_fixture)
    responses = {}
    java_calls = []
    database_calls = []
    today = date.today()

    def java(request):
        if request.url.path == '/api/internal/permissions/insight-price-view':
            params = request.url.params
            assert params['factoryId'] == 'F006'
            assert params['spec'] == 'AR_AP'
            grant = responses.get('AR_AP', params['role'] in {'factory_super_admin', 'finance_manager'})
            if grant is None:
                raise httpx.ConnectError('Java unavailable', request=request)
            return httpx.Response(200, json={'success': True, 'data': {'allowed': grant}},
                                  headers={'X-Insight-Price-Spec': 'AR_AP'})
        assert request.url.path == '/api/mobile/F006/finance/report/cash-flow'
        assert dict(request.url.params) == {
            'startYear': str(today.year), 'startMonth': str(today.month),
            'endYear': str(today.year), 'endMonth': str(today.month),
        }
        token = request.headers['authorization']
        java_calls.append(token)
        status, data, headers = responses[token]
        if status is None:
            raise httpx.ConnectError('Java unavailable', request=request)
        if status == 'timeout':
            raise httpx.ReadTimeout('Java timeout', request=request)
        data = dict(data)
        success = data.pop('_success', True)
        return httpx.Response(status, json={'success': success, 'data': data}, headers=headers)

    def java_client(**kwargs):
        return REAL_CLIENT(transport=httpx.MockTransport(java), **kwargs)

    async def empty(*args, **kwargs):
        return [], [], []

    async def pool():
        return FakePool({
            finance_sources.CASH_SQL: [
                {'voucher_id': 'v1', 'voucher_date': today, 'subject_code': '1002', 'debit': 237.50, 'credit': 0},
                {'voucher_id': 'v1', 'voucher_date': today, 'subject_code': '6001', 'debit': 0, 'credit': 237.50},
            ],
            finance_sources.AR_SQL: [
                {'单据ID': 'ar1', '客户': 'QA', '未收金额': 48, '到期日': today, '截至日': today,
                 '核销状态': 'UNPAID', '币种': 'CNY', '原始应收金额': 48, '已核销金额': 0},
            ],
            'FROM inventory_ledger_snapshots': responses.get('history', []),
            's.closing_qty AS "库存数量", s.closing_amount AS "期末库存金额"': [
                {**row, '期末库存金额': 73591.25} for row in responses.get('history', [])
            ],
        }, database_calls)

    monkeypatch.setenv('JAVA_API_BASE_URL', 'http://127.0.0.1:11010')
    monkeypatch.setenv('INTERNAL_API_SECRET', 'fixture')
    monkeypatch.setattr(finance_auth.httpx, 'AsyncClient', java_client)
    monkeypatch.setattr(finance_sources.config, 'get_cretas_pool', pool)
    for loader in (sources, operational_sources, captured_sources, trusted_business_sources):
        monkeypatch.setattr(loader, 'load', empty)
    return responses, java_calls, database_calls


def caller(token='owner', user=1309, locale='zh-CN', role='factory_super_admin'):
    app = app_for(user=user, role=role)

    @app.middleware('http')
    async def authenticated(request, call_next):
        request.state.auth_method = 'jwt'
        return await call_next(request)

    return REAL_CLIENT(transport=httpx.ASGITransport(app=app), base_url='http://test',
                       headers={'Authorization': f'Bearer {token}', 'Accept-Language': locale})


async def recommendations(client, **params):
    response = await client.post('/factory-recommendations', json={'use_ai': False, **params})
    assert response.status_code == 200, response.text
    return response.json()['data']


def cards_for(data, prefix):
    return [card for card in data['recommendations'] if card['source'].startswith(prefix)]


@pytest.mark.asyncio
@pytest.mark.parametrize('case', [
    'allowed', 'masked', *[f'null:{name}' for name in NET_AMOUNTS],
    *[f'missing:{name}' for name in NET_AMOUNTS],
    'denied', 'unsuccessful', 'restricted', 'row-scope-header', 'missing-scope', 'wrong-factory', 'network',
    'upstream-error', 'upstream-unauthenticated', 'timeout',
])
async def test_cashflow_source_requires_full_scope_and_every_net_amount(finance_http, case):
    responses, java_calls, database_calls = finance_http
    data = dict(CASH_FLOW_DTO)
    headers = {}
    status = 200
    if case == 'masked':
        data.update(dict.fromkeys((*NET_AMOUNTS, 'beginningCash', 'endingCash')))
    elif case.startswith('null:'):
        data[case.split(':')[1]] = None
    elif case.startswith('missing:'):
        data.pop(case.split(':')[1])
    elif case == 'denied':
        status = 403
    elif case == 'unsuccessful':
        data['_success'] = False
    elif case == 'restricted':
        data['scopeApplied'] = True
    elif case == 'row-scope-header':
        headers['X-Finance-Row-Scope'] = 'restricted'
    elif case == 'missing-scope':
        data.pop('scopeApplied')
    elif case == 'wrong-factory':
        data['factoryId'] = 'OTHER'
    elif case == 'network':
        status = None
    elif case == 'upstream-error':
        status = 502
    elif case == 'upstream-unauthenticated':
        status = 401
    elif case == 'timeout':
        status = 'timeout'
    responses['Bearer owner'] = status, data, headers

    async with caller() as client:
        result = await recommendations(client)
        cash = cards_for(result, 'cashflow')
        sql = [statement for method, statement, _ in database_calls if method == 'fetch']
        assert java_calls == ['Bearer owner']
        full_scope = case in {'allowed', 'masked'} or case.startswith(('missing:', 'null:'))
        assert (finance_sources.HISTORY_AMOUNT_SQL if full_scope else finance_sources.HISTORY_SQL) in sql
        assert (finance_sources.AR_SQL in sql) is full_scope
        assert bool(cards_for(result, 'receivables')) is full_scope
        if case == 'allowed':
            assert finance_sources.CASH_SQL in sql and cash
            detail = await client.post('/factory-details', json={'context_id': cash[0]['detailContext']['id']})
            assert detail.status_code == 200, detail.text
            assert detail.json()['data']['rows'][0]['现金流金额'] == 237.50
        else:
            assert finance_sources.CASH_SQL not in sql
            assert not cash
            if case in {'unsuccessful', 'missing-scope', 'wrong-factory', 'network',
                        'upstream-error', 'upstream-unauthenticated', 'timeout'}:
                expected = {'id': 'cashflow.unavailable', 'title': '现金流',
                            'missing': ['暂时无法确认权限，请稍后重试']}
            else:
                expected = {'id': 'cashflow.permissions', 'title': '现金流', 'missing': ['财务报表金额查看权限']}
            assert expected in result['unavailable']


@pytest.mark.asyncio
async def test_cashflow_context_rechecks_revocation_and_ar_keeps_full_scope(finance_http):
    responses, java_calls, _ = finance_http
    responses['Bearer owner'] = 200, CASH_FLOW_DTO, {}
    async with caller() as owner, caller('peer', user=1310) as peer:
        initial = await recommendations(owner)
        cash_id = cards_for(initial, 'cashflow')[0]['detailContext']['id']
        ar_id = cards_for(initial, 'receivables')[0]['detailContext']['id']
        responses['Bearer owner'] = 200, {**CASH_FLOW_DTO, **dict.fromkeys(NET_AMOUNTS)}, {}
        cross_user = await peer.post('/factory-details', json={'context_id': cash_id})
        assert cross_user.status_code == 403
        assert java_calls == ['Bearer owner']
        revoked = await owner.post('/factory-details', json={'context_id': cash_id})
        assert revoked.status_code == 403
        assert 'data' not in revoked.json()
        ar = await owner.post('/factory-details', json={'context_id': ar_id})
        assert ar.status_code == 200
        assert ar.json()['data']['rows'][0]['未收金额'] == 48
        assert java_calls == ['Bearer owner'] * 3


@pytest.mark.asyncio
@pytest.mark.parametrize('role,route_status,java_status,statement_allowed,receivables_allowed', [
    ('factory_super_admin', 200, 200, True, True),
    ('finance_manager', 200, 200, True, True),
    ('viewer', 200, 200, False, False),
    ('cashier', 403, 200, False, False),
    ('platform_admin', 200, 200, True, False),
    ('platform_super_admin', 200, 403, False, False),
])
async def test_default_amount_visibility_matches_main(
    finance_http, role, route_status, java_status, statement_allowed, receivables_allowed,
):
    responses, _, database_calls = finance_http
    responses['Bearer owner'] = java_status, CASH_FLOW_DTO if statement_allowed else MASKED_CASH_FLOW_DTO, {}
    async with caller(role=role) as client:
        response = await client.post('/factory-recommendations', json={'use_ai': False})
    assert response.status_code == route_status
    result = response.json().get('data') or {'recommendations': []}
    sql = [statement for method, statement, _ in database_calls if method == 'fetch']
    assert bool(cards_for(result, 'cashflow')) is statement_allowed
    assert bool(cards_for(result, 'receivables')) is receivables_allowed
    assert (finance_sources.CASH_SQL in sql) is statement_allowed
    assert (finance_sources.AR_SQL in sql) is receivables_allowed


@pytest.mark.asyncio
@pytest.mark.parametrize('role,grant', [
    ('viewer', False), ('department_admin', False), ('dispatcher', False),
    ('finance_manager', None), ('finance_manager', True), ('cashier', True), ('viewer', True),
])
async def test_ar_ap_factory_analysis_and_snapshot(monkeypatch, finance_http, role, grant):
    from smartbi_compat import _rbac_role
    from . import selection
    if role == 'cashier':
        # Simulate independent analytics admission only. Default cashier remains 403 above.
        for module in (_rbac_role, selection):
            monkeypatch.setattr(module, 'ANALYTICS_READ_ROLES', module.ANALYTICS_READ_ROLES | {role})
    responses, _, calls = finance_http
    responses['Bearer owner'] = 200, MASKED_CASH_FLOW_DTO, {}
    responses['AR_AP'] = grant
    monkeypatch.setattr(conversation_store, '_STORE', conversation_store.MemoryConversationStore())

    async def provider(_slot, payload, *, content_validator, **kwargs):
        catalog = json.loads(payload['messages'][1]['content'])['catalog']
        content = json.dumps({'selected_ids': [catalog[0]['id']]})
        assert content_validator(content) is None
        return {'choices': [{'message': {'content': content}}]}

    monkeypatch.setattr('common.llm_router.call_chain', provider)
    async with caller(role=role) as client:
        async def ask():
            response = await client.post('/factory-analysis', json={'question': '查看应收账龄', 'source': 'business'})
            assert response.status_code == 200, response.text
            return response.json()['data']

        if grant:
            data = await ask()
            if role == 'viewer':
                assert any(sql == finance_sources.HISTORY_SQL for _, sql, _ in calls)
            card = cards_for(data, 'receivables')[0]
            payload = {'context_id': card['detailContext']['id']}
            detail = await client.post('/factory-details', json=payload)
            assert detail.json()['data']['rows'][0]['未收金额'] == 48
            responses['AR_AP'] = False
            revoked = await client.post('/factory-details', json=payload)
            assert revoked.status_code == 403 and 'data' not in revoked.json()
            calls.clear()
        hidden = await ask()
        assert not any(sql == finance_sources.AR_SQL for _, sql, _ in calls)
        assert not cards_for(hidden, 'receivables')
        assert all(item['sourceKey'] != 'receivables' for item in hidden['catalog'])
        assert hidden['amountsHidden'] is True and hidden['receivableAmount'] is None
        assert hidden['arApAmountNotice'] == '没有查看往来金额的权限'


@pytest.mark.asyncio
@pytest.mark.parametrize('role,restricted,visible', [
    ('department_admin', False, True),
    ('viewer', False, False),
    ('department_admin', True, False),
])
async def test_inventory_amount_independent_of_ar_ap(finance_http, role, restricted, visible):
    responses, _, calls = finance_http
    responses['Bearer owner'] = 200, {**MASKED_CASH_FLOW_DTO, 'scopeApplied': restricted}, {}
    responses['AR_AP'] = False
    responses['history'] = [{'日期': date.today(), '原料': 'QA', '单位': 'kg', '库存数量': 12}]
    async with caller(role=role) as client:
        data = await recommendations(client)
        assert data['amountsHidden'] is True and data['receivableAmount'] is None
        assert not any(sql == finance_sources.AR_SQL for _, sql, _ in calls)
        [history] = [sql for method, sql, _ in calls if method == 'fetch' and 'inventory_ledger_snapshots' in sql]
        [card] = cards_for(data, 'historical-inventory')
        detail = await client.post('/factory-details', json={'context_id': card['detailContext']['id']})
        if visible:
            assert detail.status_code == 200, detail.text
            assert detail.json()['data']['rows'][0]['期末库存金额'] == 73591.25
        else:
            assert detail.status_code == 403 and 'data' not in detail.json()
            assert '73591.25' not in json.dumps(data)
        assert ('closing_amount' in history) is visible


@pytest.mark.asyncio
async def test_viewer_with_statement_permission_can_read_cashflow_and_details(finance_http):
    responses, java_calls, database_calls = finance_http
    responses['Bearer owner'] = 200, CASH_FLOW_DTO, {}
    async with caller(role='viewer') as viewer:
        result = await recommendations(viewer)
        cash = cards_for(result, 'cashflow')
        assert cash and not cards_for(result, 'receivables')
        payload = {'context_id': cash[0]['detailContext']['id']}
        detail = await viewer.post('/factory-details', json=payload)
        assert detail.status_code == 200, detail.text
        assert detail.json()['data']['rows'][0]['现金流金额'] == 237.50
        responses['Bearer owner'] = 'timeout', CASH_FLOW_DTO, {}
        unavailable = await viewer.post('/factory-details', json=payload)
        assert unavailable.status_code == 503
        assert unavailable.json() == {'detail': '暂时无法确认权限，请稍后重试'}
        responses['Bearer owner'] = 200, MASKED_CASH_FLOW_DTO, {}
        denied = await viewer.post('/factory-details', json=payload)
        assert denied.status_code == 403 and 'data' not in denied.json()
    assert java_calls == ['Bearer owner'] * 4
    assert [sql for method, sql, _ in database_calls if method == 'fetch'] == [
        finance_sources.HISTORY_SQL, finance_sources.CASH_SQL,
    ]


@pytest.mark.asyncio
@pytest.mark.parametrize('locale,title,denial,retry', [
    ('zh-CN', '应收', '金额指标查看权限', '暂时取不到应收数据，请稍后重试'),
    ('en-US', 'Receivables', 'Permission to view monetary metrics',
     'Receivables are temporarily unavailable. Please try again later.'),
    ('it-IT', 'Crediti', 'Permesso di visualizzare gli indicatori monetari',
     'I dati sui crediti sono temporaneamente indisponibili. Riprova più tardi.'),
])
async def test_receivables_gap_uses_requested_locale_and_distinguishes_timeout(
    finance_http, locale, title, denial, retry,
):
    responses, _, database_calls = finance_http
    async with caller(locale=locale) as client:
        for status, gap_id, message in [
            (403, 'finance.permissions', denial),
            (401, 'finance.unavailable', retry),
            ('timeout', 'finance.unavailable', retry),
            (502, 'finance.unavailable', retry),
        ]:
            responses['Bearer owner'] = status, CASH_FLOW_DTO, {}
            result = await recommendations(client)
            assert not cards_for(result, 'receivables')
            assert {'id': gap_id, 'title': title, 'missing': [message]} in result['unavailable']
    assert all(sql != finance_sources.AR_SQL for _, sql, _ in database_calls)


@pytest.mark.asyncio
async def test_shared_cashflow_snapshot_revocation_denies_before_reading_rows(monkeypatch, finance_http):
    responses, java_calls, _ = finance_http
    responses['Bearer owner'] = 200, CASH_FLOW_DTO, {}
    store_calls = []
    source = 'cashflow · existing snapshot'
    values = {'rows': [{'日期': str(date.today()), '现金流金额': 237.50}], 'columns': ['日期', '现金流金额']}
    metadata = {
        **_metadata(owner_user=1309, guard=False, columns=values['columns'], price_columns=['现金流金额']),
        'context_id': 'shared-context', 'source': source, 'dimensions': {'fields': ['日期']},
    }
    monkeypatch.setattr(detail_store.config, 'get_pg_pool', _pool_getter(_Pool(metadata, values, store_calls)))
    monkeypatch.setattr(detail_store, 'finance_requirement_shared', SHARED_REQUIREMENT)
    monkeypatch.setattr(detail_store, 'page_shared', SHARED_PAGE)
    payload = {'context_id': 'shared-context'}

    async with caller() as owner, caller('peer', user=1310) as peer:
        granted = await owner.post('/factory-details', json=payload)
        assert granted.status_code == 200, granted.text
        assert granted.json()['data']['rows'] == values['rows']
        assert any(method == 'fetchrow' and 's.rows,s.columns' in sql for method, sql, _ in store_calls)
        store_calls.clear()
        assert (await peer.post('/factory-details', json=payload)).status_code == 403
        assert java_calls == ['Bearer owner']
        responses['Bearer owner'] = 200, {**CASH_FLOW_DTO, **dict.fromkeys(NET_AMOUNTS)}, {}
        assert (await owner.post('/factory-details', json=payload)).status_code == 403
    assert java_calls == ['Bearer owner'] * 2
    assert len([sql for method, sql, _ in store_calls if method == 'fetchrow']) == 2
    assert all('s.rows,s.columns' not in sql for method, sql, _ in store_calls if method == 'fetchrow')


@pytest.mark.asyncio
async def test_cashflow_ranking_cache_separates_same_role_with_different_statement_access(
    monkeypatch, finance_http, analysis_cache,
):
    responses, java_calls, database_calls = finance_http
    responses['Bearer owner'] = 200, CASH_FLOW_DTO, {}
    responses['Bearer peer'] = 200, {**CASH_FLOW_DTO, **dict.fromkeys(NET_AMOUNTS)}, {}
    ranked_ids = []

    async def rank(candidates, _lookup):
        ranked_ids.append([card['id'] for card in candidates])
        return [{'id': card['id'], 'reason_code': 'observe'} for card in candidates]

    monkeypatch.setattr(ranking, '_rank_rows', rank)
    async with caller() as owner, caller('peer', user=1310) as peer:
        first = await recommendations(owner, use_ai=True)
        warm = await recommendations(owner, use_ai=True)
        denied = await recommendations(peer, use_ai=True)
        repeated = await recommendations(peer, use_ai=True)
    assert first['cacheHit'] is False and warm['cacheHit'] is True
    assert cards_for(warm, 'cashflow') and not cards_for(denied, 'cashflow')
    assert denied['cacheHit'] is False and repeated['cacheHit'] is True
    assert cards_for(repeated, 'receivables') and not cards_for(repeated, 'cashflow')
    assert len(ranked_ids) == 2 and set(ranked_ids[1]) < set(ranked_ids[0])
    assert java_calls == ['Bearer owner'] * 2 + ['Bearer peer'] * 2
    assert sum(method == 'fetch' and sql == finance_sources.CASH_SQL for method, sql, _ in database_calls) == 2


@pytest.mark.asyncio
async def test_factory_analysis_cache_reuses_only_currently_authorized_cashflow(
    monkeypatch, finance_http, analysis_cache,
):
    responses, _, _ = finance_http
    responses['Bearer owner'] = 200, CASH_FLOW_DTO, {}
    responses['Bearer peer'] = 200, {**CASH_FLOW_DTO, **dict.fromkeys(NET_AMOUNTS)}, {}
    responses['Bearer granted-viewer'] = 200, CASH_FLOW_DTO, {}
    monkeypatch.setattr(conversation_store, '_STORE', conversation_store.MemoryConversationStore())
    planner_picks = []

    async def provider(_slot, payload, *, content_validator, **kwargs):
        catalog = json.loads(payload['messages'][1]['content'])['catalog']
        selected = next((item for item in catalog if item['sourceKey'] == 'cashflow'), catalog[0])
        planner_picks.append(selected['sourceKey'])
        content = json.dumps({'selected_ids': [selected['id']]})
        assert content_validator(content) is None
        return {'choices': [{'message': {'content': content}}]}

    monkeypatch.setattr('common.llm_router.call_chain', provider)

    async def ask(client):
        response = await client.post('/factory-analysis', json={'question': '看现金流', 'source': 'business'})
        assert response.status_code == 200, response.text
        return response.json()['data']

    async with caller() as owner, caller('peer', user=1310) as peer:
        first, repeated = await ask(owner), await ask(owner)
        denied = await ask(peer)
    async with caller('granted-viewer', user=1311, role='viewer') as granted_viewer:
        granted = await ask(granted_viewer)
    assert first['status'] == repeated['status'] == 'answered'
    assert first['cacheHit'] is False and repeated['cacheHit'] is True
    assert cards_for(repeated, 'cashflow') and repeated['facts']
    assert denied['cacheHit'] is False and not cards_for(denied, 'cashflow')
    assert all(item['sourceKey'] != 'cashflow' for item in denied['catalog'])
    assert all(not str(fact['source']).startswith('cashflow') for fact in denied['facts'])
    assert granted['status'] == 'answered' and cards_for(granted, 'cashflow')
    assert all(item['sourceKey'] != 'receivables' for item in granted['catalog'])
    assert planner_picks == ['cashflow', 'receivables', 'cashflow']


@pytest.mark.asyncio
@pytest.mark.parametrize('locale,title,permission', [
    ('en-US', 'Cash flow', 'Permission to view financial statement amounts'),
    ('it-IT', 'Flusso di cassa', 'Permesso di visualizzare gli importi dei bilanci'),
])
async def test_cashflow_gap_uses_requested_locale(finance_http, locale, title, permission):
    responses, _, _ = finance_http
    responses['Bearer owner'] = 200, {**CASH_FLOW_DTO, **dict.fromkeys(NET_AMOUNTS)}, {}
    async with caller(locale=locale) as client:
        result = await recommendations(client)
    assert {'id': 'cashflow.permissions', 'title': title, 'missing': [permission]} in result['unavailable']


@pytest.mark.asyncio
async def test_cashflow_gap_falls_back_for_locale_without_copy(finance_http):
    _, _, gaps = await finance_sources.load(
        'F001', SimpleNamespace(period_type='all'),
        finance_auth.NO_FINANCE_ACCESS, locale='xx-XX')
    gap = next(item for item in gaps if item['id'] == 'cashflow.permissions')
    assert gap['title'] == '现金流'


@pytest.mark.asyncio
async def test_stored_finance_upload_uses_full_scope_without_statement_amounts(finance_http):
    responses, java_calls, _ = finance_http
    responses['Bearer owner'] = 200, {**CASH_FLOW_DTO, **dict.fromkeys(NET_AMOUNTS)}, {}
    request = SimpleNamespace(headers={'authorization': 'Bearer owner'},
                              state=SimpleNamespace(role='factory_super_admin', factory_id='F006'))
    report = {'source': {'type': 'finance', 'uploadId': 42}, 'items': [{'sourceRefs': [{'rowNumber': 1}]}]}
    assert await alert_datasets.for_request(report, request, stored=True) == report
    assert java_calls == ['Bearer owner']

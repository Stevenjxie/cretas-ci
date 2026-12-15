"""HTTP contracts backed by isolated PostgreSQL temporary tables."""
import json
import os
from pathlib import Path

import asyncpg
import pytest
import pytest_asyncio

from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401
from . import finance_sources
from .test_cashflow_permissions import (
    MASKED_CASH_FLOW_DTO, caller, cards_for, finance_http, recommendations,  # noqa: F401
)


@pytest.mark.parametrize('role,factory', [
    ('procurement_manager', 'F006'),
    ('cashier', 'F006'),
    ('warehouse_manager', 'F006'),
    ('finance_manager', 'other'),
])
async def test_snapshot_skips_require_analytics_and_same_factory(role, factory, monkeypatch):
    async def unexpected_read(_factory):
        pytest.fail('denied snapshot list must not reach storage')

    monkeypatch.setattr(finance_sources, 'snapshot_skips', unexpected_read)
    async with caller(role=role) as client:
        response = await client.get('/inventory-snapshot-skips', params={'factory_id': factory})
        assert response.status_code == 403


@pytest_asyncio.fixture
async def snapshots(finance_http, monkeypatch):
    responses, _, _ = finance_http
    responses['Bearer owner'] = 200, MASKED_CASH_FLOW_DTO, {}
    responses['AR_AP'] = False
    dsn = os.environ.get('SMARTBI_PG_DSN')
    if not dsn or not dsn.endswith('_test'):
        pytest.skip('Requires the isolated CI PostgreSQL database')
    async with asyncpg.create_pool(dsn, min_size=1, max_size=1) as pool:
        await pool.execute("""
            CREATE TEMP TABLE accounting_periods(id text, factory_id text, year int, month int,
                status text default 'CLOSED', deleted_at timestamp);
            CREATE TEMP TABLE raw_material_types(id text, factory_id text, name text, deleted_at timestamp);
            INSERT INTO raw_material_types VALUES ('A','F006','海盐',NULL),('A','other','外厂盐',NULL);
            CREATE TEMP TABLE inventory_ledger_snapshots(id int, factory_id text, accounting_period_id text,
                material_type_id text, unit text, closing_qty numeric, customer_closing_qty numeric,
                closing_amount numeric, snapshot_type text default 'PERIOD_CLOSE', deleted_at timestamp);
            CREATE TEMP TABLE operation_logs(id int, factory_id text, entity_id text, action text, new_value jsonb,
                module text default 'FINANCE', entity_type text default 'AccountingPeriod',
                created_at timestamp default now(), success boolean default true, deleted_at timestamp);
            INSERT INTO accounting_periods VALUES ('jan','F006',2026,1),('feb','F006',2026,2);
            INSERT INTO inventory_ledger_snapshots VALUES
                (1,'F006','jan','A','kg',20,NULL,98765),(2,'F006','feb','A','kg',12,5,73591.25);
            INSERT INTO operation_logs VALUES
                (1,'F006','jan','CREATE_INVENTORY_SNAPSHOTS','{"skippedMaterials":{"resolved":"NEGATIVE_OWN_STOCK"}}'),
                (2,'F006','jan','REGENERATE_INVENTORY_SNAPSHOTS','{"month":"2026-01"}'),
                (3,'F006','feb','CREATE_INVENTORY_SNAPSHOTS','{"skippedMaterials":{"B":"INVALID_SETTLEMENT_REVERSAL","C":"OWNERSHIP_UNRESOLVED"}}'),
                (4,'other','feb','CREATE_INVENTORY_SNAPSHOTS','{"skippedMaterials":{"foreign":"NEGATIVE_OWN_STOCK"}}');
        """)

        ddl = (Path(__file__).parents[2] / 'database/migrations/'
               'V20261101_18__factory_chart_detail_contexts.sql').read_text(encoding='utf-8')
        for statement in ddl.split(';'):
            if 'CREATE TABLE IF NOT EXISTS smart_bi_factory_chart_detail_' in statement:
                await pool.execute(statement.replace('CREATE TABLE IF NOT EXISTS', 'CREATE TEMP TABLE'))

        async def get_pool():
            return pool

        monkeypatch.setattr(finance_sources.config, 'get_cretas_pool', get_pool)
        monkeypatch.setattr(finance_sources.config, 'get_pg_pool', get_pool)
        yield pool


def _content(card):
    # detailContext carries a random id and expiresAt with microseconds, which can
    # contain any digit run (12-15: 98765 matched once). Amount checks cover the rest.
    return json.dumps({k: v for k, v in card.items() if k != 'detailContext'}, ensure_ascii=False)


@pytest.mark.asyncio
async def test_history_chart_amount_check_ignores_context_timestamp(snapshots, monkeypatch):
    from datetime import datetime as real, timezone
    from . import detail_store

    class Fixed(real):
        @classmethod
        def now(cls, tz=None):
            return real(2026, 12, 15, 17, 0, 0, 987650, tzinfo=tz or timezone.utc)

    monkeypatch.setattr(detail_store, 'datetime', Fixed)
    async with caller(role='viewer') as client:
        [card] = cards_for(await recommendations(client), 'historical-inventory')
    assert '98765' in card['detailContext']['expiresAt']
    assert '98765' not in _content(card) and '73591.25' not in _content(card)


@pytest.mark.asyncio
@pytest.mark.parametrize('role', ['department_admin', 'viewer'])
async def test_history_chart(snapshots, role):
    async with caller(role=role) as client:
        data = await recommendations(client)
        [card] = cards_for(data, 'historical-inventory')
        assert card['title'] == '海盐关账库存余额'
        series = card['chart']['echartsOption']['series']
        assert [(s['name'], s['data']) for s in series] == [
            ('实物总量', [20, 12]), ('客供数量', [None, 5]), ('自有数量', [None, 7])]
        assert '旧口径，无法拆分' in str(card['findings'])
        assert '2 个物料未计入' in str(card['findings'])
        assert '98765' not in _content(card)
        assert ('73591.25' in _content(card)) == (role == 'department_admin')
        assert 'closing_amount' not in finance_sources.HISTORY_SQL
        saved = await snapshots.fetchval(
            "SELECT rows::text FROM pg_temp.smart_bi_factory_chart_detail_snapshots WHERE source LIKE 'historical-inventory%'")
        assert saved and '98765' not in saved
        assert ('73591.25' in saved) == (role == 'department_admin')


@pytest.mark.asyncio
async def test_history_details(snapshots):
    async with caller(role='department_admin') as client:
        [card] = cards_for(await recommendations(client), 'historical-inventory')
        detail = await client.post('/factory-details', json={'context_id': card['detailContext']['id']})
        rows = detail.json()['data']['rows']
        assert [r['原料'] for r in rows] == ['A', 'A', 'B', 'C']
        old, current, bad, unknown = rows
        assert old['快照状态'] == '旧口径，无法拆分'
        assert old['期末库存金额'] is old['客供数量'] is old['自有数量'] is None
        assert float(current['自有数量']) == 7 and float(current['客供数量']) == 5
        assert float(current['期末库存金额']) == 73591.25
        assert bad['库存数量'] is None and '撤销' in bad['快照状态']
        assert unknown['库存数量'] is None and '归属' in unknown['快照状态']


@pytest.mark.asyncio
async def test_close_warnings_and_all_skipped(snapshots):
    await snapshots.execute('DELETE FROM pg_temp.inventory_ledger_snapshots')
    async with caller() as client:
        path = '/inventory-snapshot-skips?factory_id='
        assert (await client.get(path + 'other')).status_code == 403
        result = await client.get(path + 'F006')
        assert result.json()['data'] == [
            {'periodId': 'feb', 'materialId': 'B', 'reason': 'INVALID_SETTLEMENT_REVERSAL'},
            {'periodId': 'feb', 'materialId': 'C', 'reason': 'OWNERSHIP_UNRESOLVED'}]
        data = await recommendations(client)
        assert not cards_for(data, 'historical-inventory')
        assert '2 个物料未计入' in str(data['unavailable'])

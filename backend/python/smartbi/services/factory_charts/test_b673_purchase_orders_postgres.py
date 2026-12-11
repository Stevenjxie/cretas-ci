"""Opt-in real PostgreSQL proof for the purchase-order ask-data SQL (B673).

Runs the frozen QUANTITY_SQL / PRICED_SQL through ``purchase_order_sources.load``
(and therefore ``sources._tenant_rows``) against a disposable schema with two
factories.  Uses PURCHASE_ORDER_TEST_PG_URL (a local disposable database on
port 55440) or, in the Python gate, the disposable cluster that
``scripts/ci/run-with-test-postgres.sh`` exports as SMARTBI_PG_DSN together with
CRETAS_WORKFLOW_PG_VERIFY=true.  On CI a missing database fails instead of
skipping; locally the tests skip.
"""
import os
import uuid
from types import SimpleNamespace
from urllib.parse import urlparse

import pytest

import smartbi.config as config
from client_requirement import completeness_calculator
from smartbi.services import insight_price_visibility
from . import purchase_order_sources

DDL = """
CREATE TABLE suppliers (id text PRIMARY KEY, factory_id text NOT NULL, name text, deleted_at timestamptz);
CREATE TABLE raw_material_types (id text PRIMARY KEY, factory_id text NOT NULL, name text, deleted_at timestamptz);
CREATE TABLE purchase_orders (
    id text PRIMARY KEY, factory_id text NOT NULL, order_number text NOT NULL, supplier_id text,
    order_date date NOT NULL, status text NOT NULL, deleted_at timestamptz);
CREATE TABLE purchase_order_items (
    id bigint PRIMARY KEY, purchase_order_id text NOT NULL, material_type_id text NOT NULL, material_name text,
    quantity numeric(15,4) NOT NULL, unit text NOT NULL, price_unit text NOT NULL,
    quantity_to_price_factor numeric(24,12) NOT NULL DEFAULT 1, unit_price numeric(15,4),
    untaxed_amount_snapshot numeric(18,2), received_quantity numeric(15,4) NOT NULL DEFAULT 0,
    deleted_at timestamptz);
CREATE TABLE purchase_receive_records (
    id text PRIMARY KEY, factory_id text NOT NULL, purchase_order_id text, status text NOT NULL,
    deleted_at timestamptz);
CREATE TABLE purchase_receive_items (
    id bigint PRIMARY KEY, receive_record_id text NOT NULL, purchase_order_item_id bigint,
    material_type_id text NOT NULL, received_quantity numeric(15,4) NOT NULL, unit text NOT NULL,
    deleted_at timestamptz);
INSERT INTO suppliers VALUES ('S1','F006','供应商甲',NULL), ('S2','F006','供应商乙',NULL), ('SX','F999','外厂供应商',NULL);
INSERT INTO raw_material_types VALUES ('M1','F006','盐',NULL), ('M2','F006','糖',NULL), ('MX','F999','外厂原料',NULL);
INSERT INTO purchase_orders VALUES
 ('PO1','F006','PO-1','S1','2026-09-03','PARTIAL_RECEIVED',NULL),
 ('PO2','F006','PO-2','S2','2026-10-05','FINANCE_APPROVED',NULL),
 ('PO3','F006','PO-3','S1','2026-10-06','DRAFT',NULL),
 ('PO4','F006','PO-4','S1','2026-10-07','CANCELLED',NULL),
 ('PO5','F006','PO-5','S1','2026-10-08','COMPLETED','2026-10-09'),
 ('PX','F999','PX-1','SX','2026-09-03','COMPLETED',NULL),
 ('PO6','F006','PO-6','S2','2026-10-10','CLOSED',NULL);
INSERT INTO purchase_order_items
 (id, purchase_order_id, material_type_id, material_name, quantity, unit, price_unit,
  quantity_to_price_factor, unit_price, untaxed_amount_snapshot, received_quantity, deleted_at) VALUES
 (1,'PO1','M1','盐',100,'kg','kg',1,2,200,0,NULL),
 (2,'PO1','M2','糖',50,'kg','kg',1,4,NULL,0,NULL),
 (3,'PO2','M1','盐',10,'箱','kg',10,3,300,0,NULL),
 (4,'PO1','M1','盐',999,'kg','kg',1,9,NULL,0,'2026-09-04'),
 (5,'PO3','M1','盐',777,'kg','kg',1,9,NULL,0,NULL),
 (6,'PO4','M1','盐',666,'kg','kg',1,9,NULL,0,NULL),
 (7,'PO5','M1','盐',555,'kg','kg',1,9,NULL,0,NULL),
 (8,'PX','MX','外厂原料',888,'kg','kg',1,9,NULL,0,NULL),
 (9,'PO6','M2','糖',30,'kg','kg',1,5,NULL,0,NULL),
 (10,'PO6','M1','盐',10,'kg','kg',1,1,NULL,0,NULL);
INSERT INTO purchase_receive_records VALUES
 ('R1','F006','PO1','CONFIRMED',NULL), ('R2','F006','PO1','DRAFT',NULL),
 ('R3','F006','PO2','CONFIRMED',NULL), ('RX','F999','PO1','CONFIRMED',NULL),
 ('R6','F006','PO6','CONFIRMED',NULL);
INSERT INTO purchase_receive_items VALUES
 (1,'R1',1,'M1',60,'kg',NULL), (2,'R1',1,'M1',40,'kg',NULL), (3,'R2',2,'M2',50,'kg',NULL),
 (4,'R1',2,'M2',20,'kg',NULL), (5,'R1',2,'M2',5,'kg','2026-09-05'), (6,'R3',3,'M1',4,'kg',NULL),
 (7,'RX',1,'M1',1000,'kg',NULL),
 -- Legacy receipt lines without the order-line link (Java resolves them by material):
 -- a DRAFT one on PO1 does not count; a CONFIRMED one on PO6 marks only the 糖 line.
 (9,'R2',NULL,'M1',70,'kg',NULL), (8,'R6',NULL,'M2',30,'kg',NULL);
"""


def _dsn():
    local = os.getenv("PURCHASE_ORDER_TEST_PG_URL")
    ci = os.getenv("SMARTBI_PG_DSN") if os.getenv("CRETAS_WORKFLOW_PG_VERIFY") == "true" else None
    value = local or ci
    if not value:
        if os.getenv("CI"):
            pytest.fail("run-with-test-postgres.sh must provide SMARTBI_PG_DSN on CI")
        pytest.skip("owned disposable PostgreSQL fixture is required")
    target = urlparse(value)
    assert target.hostname in {"127.0.0.1", "localhost"}, "dedicated local test cluster only"
    assert target.port == 55440 or (value == ci and target.username == "cretas_ci"
                                    and target.path == "/cretas_workflow_verify_test"), "owned disposable cluster only"
    import asyncpg
    return value, asyncpg


@pytest.fixture
async def pg_pool(monkeypatch):
    dsn, asyncpg = _dsn()
    schema = "b673_po_" + uuid.uuid4().hex[:10]
    admin = await asyncpg.connect(dsn)
    await admin.execute(f'CREATE SCHEMA "{schema}"')
    await admin.execute(f'SET search_path TO "{schema}"')
    await admin.execute(DDL)
    pool = await asyncpg.create_pool(dsn, min_size=1, max_size=2, server_settings={"search_path": schema})

    async def get_pool():
        return pool

    monkeypatch.setattr(config, "get_cretas_pool", get_pool)
    try:
        yield pool
    finally:
        await pool.close()
        await admin.execute(f'DROP SCHEMA "{schema}" CASCADE')
        await admin.close()


def _request():
    return SimpleNamespace(period_type="all", year=2026, start_month=1, end_month=12)


async def _datasets(monkeypatch, can_price):
    async def allowed(*_args):
        return True

    async def price(_request, spec):
        assert spec == "PURCHASE"
        return can_price

    monkeypatch.setattr(completeness_calculator, "_java_user_has_any_permission", allowed)
    monkeypatch.setattr(insight_price_visibility, "can_view_insight_prices_for_spec", price)
    auth = SimpleNamespace(state=SimpleNamespace(user_id=1309, factory_id="F006", role="factory_super_admin"))
    datasets, errors, gaps = await purchase_order_sources.load("F006", _request(), auth)
    assert errors == []
    return datasets, errors, gaps


async def _load(monkeypatch, can_price):
    datasets, _errors, gaps = await _datasets(monkeypatch, can_price)
    assert (datasets[0].currency == "CNY") is can_price
    return datasets[0].frame, gaps


async def test_priced_rows_are_tenant_scoped_effective_order_lines(pg_pool, monkeypatch):
    frame, gaps = await _load(monkeypatch, True)
    assert gaps == []
    rows = {int(r["订单行ID"]): r for r in frame.to_dict("records")}
    # Only F006, effective status (CLOSED included), undeleted order and line.
    assert sorted(rows) == [1, 2, 3, 9, 10]
    assert set(frame["原料"]) == {"盐", "糖"} and "外厂原料" not in set(frame["原料"])
    # Confirmed, same-factory, same-order, undeleted, same-unit receipts only.
    assert float(rows[1]["实收数量"]) == 100 and float(rows[2]["实收数量"]) == 20
    assert float(rows[3]["实收数量"]) == 0 and int(rows[3]["收货单位不一致行数"]) == 1
    # Unlinked confirmed receipt lines: counted for the same-material line of the
    # same order only; DRAFT ones never count.
    assert {i: int(rows[i]["未关联订单行收货行数"]) for i in rows} == {1: 0, 2: 0, 3: 0, 9: 1, 10: 0}
    # Untaxed snapshot wins; otherwise quantity x factor x unit price.
    assert [float(rows[i]["订单金额"]) for i in (1, 2, 3, 9, 10)] == [200.0, 200.0, 300.0, 150.0, 10.0]
    assert float(rows[3]["计价数量"]) == 100 and rows[3]["价格单位"] == "kg"


async def test_quantity_tier_reads_no_price_columns(pg_pool, monkeypatch):
    frame, gaps = await _load(monkeypatch, False)
    assert purchase_order_sources.PRICE_COLUMNS_READ.isdisjoint(frame.columns)
    assert not [c for c in frame.columns if "金额" in c or "单价" in c]
    assert sorted(int(i) for i in frame["订单行ID"]) == [1, 2, 3, 9, 10]
    assert [gap["id"] for gap in gaps] == ["purchase-order.amount"]


async def test_unlinked_receipt_line_is_a_gap_not_zero(pg_pool, monkeypatch):
    """Java counts an unlinked receipt against the same-material line (with unit
    conversion); this source cannot, so that line leaves the comparison as a gap."""
    datasets, _errors, _gaps = await _datasets(monkeypatch, False)
    candidates, gaps = purchase_order_sources.build(datasets[0], _request())
    fulfillment = {c["id"].split(":")[0]: c for c in candidates if c["id"].startswith("order.line-fulfillment@")}
    shown = {row["label"]: (row["ordered"], row["received"]) for row in fulfillment["order.line-fulfillment@kg"]["tableData"]}
    # PO-6 糖 (unlinked confirmed receipt) is not shown as received 0; PO-6 盐 is a true 0.
    assert shown == {"PO-1 · 盐": (100, 100), "PO-1 · 糖": (50, 20), "PO-6 · 盐": (10, 0)}
    missing = [m for gap in gaps if gap["id"] == "order.line-fulfillment@kg" for m in gap["missing"]]
    assert missing == ["1行有未关联订单行的确认收货，无法按订单行核实实收，未计入对比"]
    missing_box = [m for gap in gaps if gap["id"] == "order.line-fulfillment@箱" for m in gap["missing"]]
    assert missing_box == ["1行收货单位与订单单位不同，未折算，未计入对比"]

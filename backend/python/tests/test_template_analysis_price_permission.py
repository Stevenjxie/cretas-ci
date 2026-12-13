"""Stored template analyses through the signed HTTP routes, per current price access."""
import copy
import json
from datetime import datetime
from types import SimpleNamespace

import httpx
import pytest
from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient

from auth_middleware import JWTAuthMiddleware
from smartbi.api import gold_reads, materialized_analytics
from smartbi.services import insight_price_visibility
from smartbi.services.materialized_analytics import price_projection, tenant_profile
from smartbi.services.materialized_analytics.compute.polars_backend import PolarsBackend
from smartbi.services.materialized_analytics.persistence import _result_to_row_fields
from smartbi.services.materialized_analytics.schema import DataSchema, Domain, Field, FieldRole
from smartbi.services.materialized_analytics.templates.anomaly_detection import AnomalyDetection
from smartbi.services.materialized_analytics.templates.category_distribution import CategoryDistribution
from smartbi.services.materialized_analytics.templates.defect_rate_top_n import DefectRateTopN
from smartbi.services.materialized_analytics.templates.monthly_trend import MonthlyTrend
from smartbi.services.materialized_analytics.templates.pareto_analysis import ParetoAnalysis
from smartbi.services.materialized_analytics.templates.top_n_by_dim import TopNByDim
from tests.test_chart_insight_answer_cache import FACTORY, SECRET, headers

UPLOAD = 4321
CODES = "monthly_trend,top_n_by_dim,category_distribution,anomaly_detection,pareto_analysis,profit_loss_statement"
# The model's wording from the 2026-11-23 production finding (F006 equipment_admin).
AI_TEXT = {
    "monthly_trend": "8月24日那天卖了1万1，但8月3日只有3千3，差了7成。",
    "top_n_by_dim": "现在全靠「演示·藤椒掌中宝」一个菜撑场面，占了44%的销售额。",
    "category_distribution": "「华北演示客户」一家就占了34.8%的生意。",
    "anomaly_detection": "发现50笔订单金额特别高，平均才174元，这些都超过300元了。",
    "pareto_analysis": "前五个产品合计卖了九万八千。",
}
PRODUCTS = ["演示·藤椒掌中宝", "演示·酱卤牛肉", "演示·黄焖鸡", "演示·红烧肉", "演示·鱼香肉丝", "演示·口水鸡500g"]


def _templates(measure):
    source = [
        {"日期": f"2026-08-{3 + i % 14:02d}", "产品": PRODUCTS[i % 6],
         "客户": ["华北演示客户", "华东演示客户", "华南演示客户"][i % 3],
         measure: 81.48 + (i * 37.91) % 252.08}
        for i in range(42)
    ]
    schema = DataSchema(
        upload_id=UPLOAD, factory_id=FACTORY, domain=Domain.SALES, row_count=len(source),
        fields=(Field("日期", FieldRole.TIME, "datetime"), Field("产品", FieldRole.DIMENSION, "string"),
                Field("客户", FieldRole.DIMENSION, "string"), Field(measure, FieldRole.MEASURE, "float")),
        primary_measure=measure, time_field="日期",
    )
    backend = PolarsBackend.from_rows(source)
    return [template().run(backend, schema) for template in (
        MonthlyTrend, TopNByDim, CategoryDistribution, AnomalyDetection, ParetoAnalysis)]


def _row(fields, **overrides):
    stored = {key: json.dumps(fields[key], ensure_ascii=False, default=str)
              for key in ("analysis_result", "chart_configs", "kpi_values", "insights")}
    return {
        "upload_id": UPLOAD, "factory_id": FACTORY, "template_code": fields["template_code"],
        "domain": "unknown", "schema_version": tenant_profile.TEMPLATE_SCHEMA_VERSION,
        "analysis_type": fields["analysis_type"], **stored,
        "created_at": datetime(2026, 11, 5), "upload_label": "演示订单.xlsx",
        "upload_created_at": datetime(2026, 11, 5), **overrides,
    }


def _rows(measure, narrated=True):
    rows = []
    for result in _templates(measure):
        assert result.applies, result.skip_reason
        if narrated:
            result.llm_insight = AI_TEXT[result.code]
        rows.append(_row(_result_to_row_fields(result)))
    rows.append(_row({
        "template_code": "profit_loss_statement", "analysis_type": "materialized:profit_loss_statement",
        "analysis_result": {"title": "利润表 合计 88,765.43 元", "data": {"行": [["主营", 88765.43]]}},
        "chart_configs": [{"series": [{"data": [88765.43]}]}], "kpi_values": {"合计": 88765.43},
        "insights": ["本期净赚八万八。"],
    }))
    return rows


@pytest.fixture
async def entry(monkeypatch):
    policy = SimpleNamespace(price=None, echo=True, price_up=True, allowed=False, available=True, calls=[], rows=_rows("销售金额"))
    monkeypatch.setenv("JAVA_API_BASE_URL", "http://127.0.0.1:10010")
    monkeypatch.setenv("INTERNAL_API_SECRET", "synthetic-insight-test-internal-key")

    def check(request):
        assert request.url.path == "/api/internal/permissions/insight-price-view"
        params = dict(request.url.params)
        policy.calls.append(params)
        assert (params["factoryId"], params["userId"]) == (FACTORY, "42")
        if params.get("spec") == "PRICE":
            granted = policy.price if policy.price is not None else params["role"] in {"finance_manager", "factory_super_admin"}
            return httpx.Response(200 if policy.price_up else 503,
                                  headers={"X-Insight-Price-Spec": "PRICE" if policy.echo else "SALES_OR_FINANCE"},
                                  json={"success": True, "data": {"allowed": granted}})
        return httpx.Response(200 if policy.available else 503,
                              json={"success": True, "data": {"allowed": policy.allowed}})

    transport = httpx.MockTransport(check)
    monkeypatch.setattr(insight_price_visibility.httpx, "AsyncClient",
                        lambda **kwargs: AsyncClient(transport=transport, **kwargs))

    class Connection:
        async def fetchval(self, sql, *args):
            assert "smart_bi_dynamic_data" in sql and args[:2] == (FACTORY, UPLOAD)
            return 4000

        async def __aenter__(self):
            return self

        async def __aexit__(self, *_):
            return False

        async def fetchrow(self, _sql, upload_id):
            return {"factory_id": FACTORY} if upload_id == UPLOAD else None

        async def fetch(self, sql, *args):
            assert sql.lstrip().upper().startswith("SELECT") and FACTORY in args
            codes = next((arg for arg in args if isinstance(arg, list)), None)
            return [row for row in copy.deepcopy(policy.rows) if codes is None or row["template_code"] in codes]

    async def pool():
        return SimpleNamespace(acquire=Connection)

    class AppConnection(Connection):
        async def fetchrow(self, sql, factory_id):
            assert (sql, factory_id) == ("SELECT type FROM factories WHERE id = $1", FACTORY)
            return {"type": "FACTORY"}

    async def app_pool():
        return SimpleNamespace(acquire=AppConnection)

    monkeypatch.setattr(tenant_profile, "get_cretas_pool", app_pool)
    monkeypatch.setattr(gold_reads, "get_pg_pool", pool)
    monkeypatch.setattr(materialized_analytics, "get_pg_pool", pool)
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET)
    app.include_router(gold_reads.router, prefix="/api/smartbi")
    app.include_router(materialized_analytics.router, prefix="/api/smartbi")
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        yield client, policy


GOLD = "/api/smartbi/gold/analysis-results"
PATHS = {
    "batch": f"{GOLD}?template_codes={CODES}",
    "pinned": f"{GOLD}?template_codes={CODES}&upload_id={UPLOAD}",
    "single": f"{GOLD}?template_code=monthly_trend",
    "by_upload": f"{GOLD}?upload_id={UPLOAD}",
    "cached": f"/api/smartbi/analytics/cached/{UPLOAD}",
}


async def _get(client, path, role="viewer", locale="zh-CN"):
    response = await client.get(path, headers={
        **headers(role=role), "Accept-Language": locale,
        "X-User-Role": "finance_manager", "X-SmartBI-Price-View": "true",
    })
    assert response.status_code == 200, response.text
    return response.text


def _items(text):
    """Both response shapes as {code: (data, charts, kpis, texts)}."""
    body = json.loads(text)
    if "results" in body:
        return {row["code"]: (row["data"], [row["chart_config"]] if row["chart_config"] else [], row["kpis"],
                              [row["insight_text"]]) for row in body["results"]}
    return {row["template_code"]: (row["analysis_result"]["data"], row["chart_configs"], row["kpi_values"],
                                   row["insights"]) for row in body["items"]}


@pytest.mark.parametrize("path", [PATHS["batch"] + "&dashboard_facts=true", PATHS["cached"]])
async def test_template_viewer_with_sales_read_but_no_price_role(entry, path):
    client, policy = entry
    policy.allowed = True  # SALES_OR_FINANCE can be true even for a non-price role.
    trend, rank = _rows("营业收入")[0], _rows("销售额")[1]
    policy.rows = [trend, rank, *_rows("销售额")[2:4]]
    for row, values, field in [(trend, [100, 80], "series"), (rank, [2000, 1600, 400], "top_rows")]:
        chart = json.loads(row["chart_configs"])[0]
        chart["series"][0]["data"] = values
        chart["xAxis"]["data"] = chart["xAxis"]["data"][:len(values)]
        result = json.loads(row["analysis_result"])
        result["data"][field] = [dict(point, total=value)
                                 for point, value in zip(result["data"][field], values)]
        row["chart_configs"], row["analysis_result"] = json.dumps([chart]), json.dumps(result)
    rank["kpi_values"] = json.dumps({"top_value": 2000, "top_label": "产品甲"})
    trend["kpi_values"] = json.dumps({"peak_value": 100, "trough_value": 80})
    before = copy.deepcopy(policy.rows)
    visible = _items(await _get(client, path, role="finance_manager"))
    hidden_text = await _get(client, path)
    hidden = _items(hidden_text)
    body = json.loads(hidden_text)
    for code, values, field, key in [
        ("monthly_trend", [100, 80], "series", "peak_value"),
        ("top_n_by_dim", [2000, 1600, 400], "top_rows", "top_value"),
    ]:
        assert visible[code][1][0]["series"][0]["data"] == values
        assert visible[code][2][key] == values[0]
        data, charts, kpis, texts = hidden[code]
        assert charts[0]["series"][0]["data"] == [None] * len(values)
        assert data[field] == [{"total": None}] * len(values)
        assert kpis[key] is None and texts == [price_projection.AMOUNTS_HIDDEN["zh-CN"]]
    assert all(row["amountsHidden"] is True for row in body.get("items", body.get("results")))
    assert hidden["top_n_by_dim"][2]["top_label"] == "产品甲"
    assert "full_total" not in hidden["top_n_by_dim"][0]
    assert sum(p["value"] for p in hidden["category_distribution"][1][0]["series"][0]["data"]) == pytest.approx(100, abs=.1)
    assert not any(text in hidden_text for text in AI_TEXT.values())
    assert policy.rows == before


def _amounts(rows):
    """Every fractional value the templates computed from the money column, as served."""
    found = set()

    def walk(node, key=""):
        if isinstance(node, dict):
            for name, value in node.items():
                walk(value, name)
        elif isinstance(node, list):
            for value in node:
                walk(value, key)
        elif isinstance(node, float) and not any(mark in key for mark in ("share", "pct", "sigma")):
            found.add(json.dumps(node))

    for row in rows:
        walk(json.loads(row["analysis_result"])["data"])
        walk(json.loads(row["kpi_values"]))
    return found


@pytest.mark.parametrize("path", PATHS.values(), ids=PATHS)
async def test_hidden_tier_full_text_has_no_amount_or_narrative(entry, path):
    client, policy = entry
    policy.allowed = True
    visible = await _get(client, path, role="finance_manager")
    amounts = _amounts(policy.rows)
    assert len(amounts) > 20 and any(value in visible for value in amounts)
    assert AI_TEXT["monthly_trend"] in visible

    policy.allowed = False
    hidden = await _get(client, path)
    assert not [value for value in amounts if value in hidden]
    for text in (*AI_TEXT.values(), "88765", "88,765", "八万八", "1万1", "3千3"):
        assert text not in hidden
    for _data, _charts, kpis, texts in _items(hidden).values():
        for key in ("top_value", "peak_value", "trough_value", "total_revenue", "mean", "max"):
            assert kpis.get(key) is None
        assert texts in ([price_projection.AMOUNTS_HIDDEN["zh-CN"]], [price_projection.ITEM_HIDDEN["zh-CN"]])
        assert "当前权限下不显示金额类分析" in texts[0] and "暂无" not in texts[0] and "上传" not in texts[0]
    body = json.loads(hidden)
    assert not body.get("missing_codes") and not body.get("never_materialized_codes")


@pytest.mark.parametrize("path", [PATHS["batch"], PATHS["cached"]], ids=["batch", "cached"])
async def test_hidden_tier_keeps_counts_shares_and_dates(entry, path):
    client, policy = entry
    stored = {row["template_code"]: json.loads(row["kpi_values"]) for row in policy.rows}
    items = _items(await _get(client, path))
    expected = {
        "monthly_trend": {"peak_period", "trough_period", "period_count", "aggregation"},
        "top_n_by_dim": {"top_label", "top_share_pct", "dim_count"},
        "category_distribution": {"top_label", "top_share_pct", "category_count"},
        "pareto_analysis": {"labels_for_80pct", "labels_for_80pct_share", "total_labels"},
    }
    for code, keys in expected.items():
        data, charts, kpis, texts = items[code]
        expected_kpis = {key: stored[code][key] for key in keys}
        expected_kpis.update({key: None for key in ("peak_value", "trough_value", "total_revenue", "top_value")
                              if key in stored[code]})
        assert kpis == expected_kpis
        assert texts == [price_projection.AMOUNTS_HIDDEN["zh-CN"]]
        if code in ("monthly_trend", "top_n_by_dim"):
            field = "series" if code == "monthly_trend" else "top_rows"
            assert data[field] and data == {field: [{"total": None}] * len(data[field])}
            assert charts == [{"series": [{"data": [None] * len(data[field])}]}]
        else:
            assert data == {} and bool(charts) == (code == "category_distribution")
    pie = items["category_distribution"][1][0]
    assert sum(row["value"] for row in pie["series"][0]["data"]) == pytest.approx(100, abs=0.1)
    # The stored anomaly row does not name its column, and retired codes have no known shape.
    for code in ("anomaly_detection", "profit_loss_statement"):
        assert items[code] == ({}, [], {}, [price_projection.ITEM_HIDDEN["zh-CN"]])


@pytest.mark.parametrize("path", PATHS.values(), ids=PATHS)
async def test_visible_tier_is_unchanged(entry, monkeypatch, path):
    client, policy = entry
    policy.allowed = True
    visible = await _get(client, path, role="finance_manager")

    async def granted(_request):
        return True

    # What these routes returned before the projection existed.
    with monkeypatch.context() as patch:
        patch.setattr(gold_reads, "can_view_insight_prices", granted)
        patch.setattr(materialized_analytics, "can_view_insight_prices", granted)
        assert await _get(client, path, role="finance_manager") == visible
    for row in policy.rows:
        if row["template_code"] in _items(visible):
            data, charts, kpis, texts = _items(visible)[row["template_code"]]
            assert data == json.loads(row["analysis_result"])["data"]
            assert charts == json.loads(row["chart_configs"])
            assert kpis == json.loads(row["kpi_values"])
            assert texts == json.loads(row["insights"])


@pytest.mark.parametrize("path", PATHS.values(), ids=PATHS)
async def test_grant_revoke_and_outage_apply_immediately(entry, path):
    client, policy = entry
    before = copy.deepcopy(policy.rows)
    hidden = await _get(client, path)
    policy.allowed = True
    visible = await _get(client, path, role="finance_manager")
    assert visible != hidden
    policy.allowed = False
    # A configured denial overrides the static finance role.
    assert _items(await _get(client, path, role="finance_manager")) == _items(hidden)
    policy.allowed, policy.available = True, False
    assert await _get(client, path) == hidden
    policy.available = True
    assert await _get(client, path, role="finance_manager") == visible
    assert len([c for c in policy.calls if "spec" not in c]) == 5 and policy.rows == before


@pytest.mark.parametrize("path", [PATHS["batch"], PATHS["cached"]])
@pytest.mark.parametrize("role,grant,visible", [
    ("warehouse_manager", True, True), ("viewer", True, True),
    ("finance_manager", False, False), ("factory_super_admin", None, True),
])
async def test_price_spec(entry, path, role, grant, visible, caplog):
    client, policy = entry
    policy.allowed, policy.price = True, grant
    before = copy.deepcopy(policy.rows)
    text = await _get(client, path, role)
    assert (AI_TEXT["monthly_trend"] in text) is visible
    assert any(v in text for v in _amounts(before)) is visible
    assert {"factoryId": FACTORY, "userId": "42", "role": role, "spec": "PRICE"} in policy.calls
    policy.price = False
    denied = await _get(client, path, role)
    assert not any(v in denied for v in _amounts(before))
    policy.price, policy.echo = True, False
    assert await _get(client, path, role) == denied
    caplog.clear()
    policy.echo, policy.price_up = True, False
    assert await _get(client, path, role) == denied
    assert "unavailable" in caplog.text
    policy.price_up, policy.allowed = True, False
    assert await _get(client, path, role) == denied
    assert policy.rows == before


async def test_internal_call_without_a_user_is_restricted(entry):
    client, policy = entry
    policy.allowed = True
    response = await client.get(PATHS["batch"], headers={
        "X-Internal-Secret": "synthetic-insight-test-internal-key", "X-Factory-Id": FACTORY,
        "X-User-Role": "finance_manager",
    })
    assert response.status_code == 200 and not policy.calls
    assert not [value for value in _amounts(policy.rows) if value in response.text]


@pytest.mark.parametrize(("locale", "words"), [
    ("zh-CN", "当前权限下不显示金额类分析"),
    ("en-US", "does not show monetary analysis"),
    ("it-IT", "analisi con importi non vengono mostrate"),
])
@pytest.mark.parametrize("path", [PATHS["batch"], PATHS["cached"]], ids=["batch", "cached"])
async def test_notice_follows_the_request_language(entry, path, locale, words):
    client, _ = entry
    items = _items(await _get(client, path, locale=locale))
    assert len(items) == 6 and all(words in texts[0] for *_, texts in items.values())


@pytest.mark.parametrize("path", [PATHS["batch"], PATHS["cached"]], ids=["batch", "cached"])
async def test_operating_quantities_stay_readable(entry, path):
    client, policy = entry
    policy.rows = _rows("产量(kg)", narrated=False)
    for row in policy.rows:
        if row["template_code"] == "top_n_by_dim":
            row["insights"] = json.dumps(["演示·藤椒掌中宝产量占44%，可复核排产。"], ensure_ascii=False)
        if row["template_code"] == "category_distribution":
            row["insights"] = json.dumps(["占34.8%，对应销售额12,345元。"], ensure_ascii=False)
    items = _items(await _get(client, path))
    for row in policy.rows[:3]:
        data, charts, kpis, _texts = items[row["template_code"]]
        assert data == json.loads(row["analysis_result"])["data"]
        assert charts == json.loads(row["chart_configs"])
        assert kpis and "unit" not in kpis
    assert items["top_n_by_dim"][3] == ["演示·藤椒掌中宝产量占44%，可复核排产。"]
    assert items["category_distribution"][3] == [price_projection.AMOUNTS_HIDDEN["zh-CN"]]
    assert items["anomaly_detection"][3] == [price_projection.ITEM_HIDDEN["zh-CN"]]


@pytest.mark.parametrize("measure", ["数值", "合计", "Total", "balance", "应收数量"])
async def test_unrecognised_or_mixed_columns_are_restricted(entry, measure):
    client, policy = entry
    policy.rows = _rows(measure)
    text = await _get(client, PATHS["batch"])
    assert not [value for value in _amounts(policy.rows) if value in text]
    items = _items(text)
    if measure != "应收数量":
        assert all(item == ({}, [], {}, [price_projection.ITEM_HIDDEN["zh-CN"]]) for item in items.values())


@pytest.mark.parametrize("label", [
    "5000以上", "12.50", "￥98", "售价98", "98元装", "1万以上", "九万级", "USD 98", 98.5,
])
async def test_amounts_inside_dimension_labels_are_dropped(entry, label):
    client, policy = entry
    for measure in ("销售金额", "产量"):
        policy.rows = _rows(measure)
        for row in policy.rows:
            kpis = json.loads(row["kpi_values"])
            result = json.loads(row["analysis_result"])
            if "top_label" in kpis:
                kpis["top_label"] = label
                for rows in (result["data"].get("top_rows"), result["data"].get("shares")):
                    if rows:
                        rows[0]["label"] = label
            row["kpi_values"], row["analysis_result"] = json.dumps(kpis), json.dumps(result)
            row["chart_configs"] = "[]" if row["template_code"] != "monthly_trend" else row["chart_configs"]
        items = _items(await _get(client, PATHS["batch"]))
        for code in ("top_n_by_dim", "category_distribution"):
            data, charts, kpis, _texts = items[code]
            if code == "top_n_by_dim":
                assert data["top_rows"] and data == {"top_rows": [{"total": None}] * len(data["top_rows"])}
            else:
                assert data == {}
            assert charts == [] and "top_label" not in kpis and "top_share_pct" in kpis


async def test_file_name_with_an_amount_is_not_returned(entry):
    client, policy = entry
    for row in policy.rows:
        row["upload_label"] = "8月销售额12万.xlsx"
    body = json.loads(await _get(client, PATHS["batch"]))
    assert {item["upload_label"] for item in body["items"]} == {None}


async def test_defect_counts_stay_but_shared_narrative_is_hidden(entry):
    client, policy = entry
    schema = DataSchema(
        upload_id=UPLOAD, factory_id=FACTORY, domain=Domain.PRODUCTION, row_count=2,
        fields=tuple(Field(name, role, kind) for name, role, kind in (
            ("工序", FieldRole.DIMENSION, "string"), ("不良数", FieldRole.MEASURE, "int"),
            ("总数", FieldRole.MEASURE, "int"))), primary_measure="销售金额",
    )
    result = DefectRateTopN().run(PolarsBackend.from_rows([
        {"工序": "分切", "不良数": 5, "总数": 100}, {"工序": "腌制", "不良数": 1, "总数": 100},
    ]), schema)
    assert result.applies, result.skip_reason
    result.llm_insight = "分切不良最高，当天卖了1万1。"
    policy.rows = [_row(_result_to_row_fields(result))]
    items = _items(await _get(client, f"{GOLD}?template_code=defect_rate_top_n"))
    data, charts, kpis, texts = items["defect_rate_top_n"]
    assert data == result.data and charts == [result.chart_config]
    assert kpis == result.kpis and texts == [price_projection.AMOUNTS_HIDDEN["zh-CN"]]

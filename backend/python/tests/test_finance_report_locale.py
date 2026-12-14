"""BI-IT-BACKEND-1212: finance profit metric descriptions follow the request Accept-Language.

Real entry point: GET /api/mobile/{factory}/smart-bi/analysis/finance?analysisType=profit through the
router with the real JWT dependency. zh-CN stays the original text; it-IT / en-US carry no Chinese.
"""
from __future__ import annotations

import os
from datetime import date
from decimal import Decimal
from time import time

import jwt
import pytest

from tests._price_assert import assert_amount_absent

os.environ.setdefault("JWT_SECRET", "finance-report-consistency-test-secret")

from smartbi_compat import finance_locale  # noqa: E402
from smartbi_compat.api import analysis_finance as mod  # noqa: E402
from smartbi_compat.auth import JWT_ALGORITHM  # noqa: E402

pytestmark = [pytest.mark.api_endpoint("analysis_finance")]

JWT_SECRET = "finance-report-consistency-test-secret"
_PATH = "/api/mobile/F006/smart-bi/analysis/finance"
_HAN = "[㐀-鿿]"

_ZH = {
    "GROSS_PROFIT": "销售收入减去销售成本",
    "GROSS_MARGIN": "毛利额占销售收入的比例",
    "NET_PROFIT": "毛利减去各项费用后的利润",
    "NET_MARGIN": "净利润占销售收入的比例",
    "ROI": "毛利额与成本的比率",
}


@pytest.fixture(autouse=True)
def _jwt_env(monkeypatch):
    monkeypatch.setenv("JWT_SECRET", JWT_SECRET)
    yield


@pytest.fixture(autouse=True)
def _factory_tenant_lookup(monkeypatch):
    class _Acquire:
        async def __aenter__(self):
            return object()

        async def __aexit__(self, *_args):
            return False

    class _Pool:
        def acquire(self):
            return _Acquire()

    async def factory_pool():
        return _Pool()

    async def factory_type(*_args, **_kwargs):
        from smartbi_compat.tenant import TenantType
        return TenantType.FACTORY

    monkeypatch.setattr("smartbi.config.get_cretas_pool", factory_pool)
    monkeypatch.setattr(mod, "get_tenant_type", factory_type)


@pytest.fixture(autouse=True)
def _priced_caller(monkeypatch):
    """This suite asserts the wording a caller WITH price access sees (no Java permission service here)."""
    from smartbi.services import dashboard_price_projection

    async def visible(_request):
        return True

    monkeypatch.setattr(dashboard_price_projection, "amounts_visible", visible)

    async def ledger(_request, spec):
        assert spec == "AR_AP"
        return True

    monkeypatch.setattr("smartbi.services.insight_price_visibility.can_view_insight_prices_for_spec", ledger)


@pytest.mark.parametrize("view", ["overview", "receivable", "payable"])
def test_finance_revoked_even_with_general_price_access(client, monkeypatch, view):
    # Overview includes generatedAt and lastUpdated, whose microseconds can spell the amount.
    monkeypatch.setattr(mod, "_utc_now_iso", lambda: "2026-12-14T20:12:17.831121")

    async def denied(_request, spec):
        assert spec == "AR_AP"
        return False

    monkeypatch.setattr("smartbi.services.insight_price_visibility.can_view_insight_prices_for_spec", denied)
    monkeypatch.setenv("SMARTBI_GOLD_READ_PRIMARY_ENABLED", "false")
    _patch_seams(monkeypatch, _rows(), {
        "AR": [{"receivable_amount": Decimal("83112.27"), "aging_days": 42}],
    })

    async def payables(*_args):
        return [{"payable_amount": Decimal("83112.27"), "payment_amount": Decimal("0"), "aging_days": 42}]

    monkeypatch.setattr(mod, "_query_finance_payable_data", payables)
    response = _finance_envelope(client, "zh-CN", view)
    assert_amount_absent(response, 83112, "83112.27")
    result = response.json()["data"]
    if view == "overview":
        assert result["receivableAging"] is None
        assert result["profitMetrics"]
        result = result["overview"]
    else:
        assert result["amountsHidden"] is True
        assert result["metrics"] is None
    assert result["arApAmountNotice"] == "没有查看往来金额的权限"


@pytest.fixture
def client():
    from fastapi import FastAPI
    from fastapi.testclient import TestClient
    app = FastAPI()
    app.include_router(mod.router)
    return TestClient(app)


def _token() -> str:
    payload = {"userId": 1, "username": "f006_admin", "role": "factory_super_admin",
               "factoryId": "F006", "exp": int(time()) + 3600}
    return jwt.encode(payload, JWT_SECRET, algorithm=JWT_ALGORITHM)


def _patch_seams(monkeypatch, sales_rows, finance_rows=None):
    async def fake_finance(_fid, _record_type, _s, _e):
        return (finance_rows or {}).get(_record_type, [])

    async def fake_sales(_fid, _s, _e):
        return sales_rows

    monkeypatch.setattr("smartbi_compat.api.analysis_finance._query_finance_data", fake_finance)
    monkeypatch.setattr("smartbi_compat.api.analysis_finance._query_finance_sales_fallback", fake_sales)


def _finance_envelope(client, accept_language, analysis_type):
    headers = {"Authorization": f"Bearer {_token()}"}
    if accept_language is not None:
        headers["Accept-Language"] = accept_language
    resp = client.get(_PATH, params={
        "startDate": "2026-10-01", "endDate": "2026-11-30", "analysisType": analysis_type,
    }, headers=headers)
    assert resp.status_code == 200, resp.text[:300]
    return resp


def _finance_response(client, accept_language, analysis_type="profit"):
    return _finance_envelope(client, accept_language, analysis_type).json()["data"]


def _descriptions(client, accept_language):
    return {m["metricCode"]: m["description"] for m in _finance_response(client, accept_language)["metrics"]}


def _rows():
    return [
        {"amount": Decimal("10000"), "cost": Decimal("7000"), "order_date": date(2026, 10, 20)},
        {"amount": Decimal("5000"), "cost": Decimal("3000"), "order_date": date(2026, 11, 3)},
    ]


def test_profit_metric_descriptions_follow_accept_language(client, monkeypatch):
    import re
    day = date(2026, 11, 3)
    _patch_seams(monkeypatch, [], {
        "REVENUE": [{"record_date": day, "category": "营业收入", "actual_amount": Decimal("100")},
                    {"record_date": day, "category": "净利润", "actual_amount": Decimal("0")}],
        "COST": [{"record_date": day, "total_cost": Decimal("70")}],
    })

    zh = _descriptions(client, "zh-CN")
    assert {k: zh[k] for k in _ZH} == _ZH
    # no header keeps the original Chinese (factory default)
    assert _descriptions(client, None)["NET_PROFIT"] == _ZH["NET_PROFIT"]

    it = _descriptions(client, "it-IT")
    assert it["NET_PROFIT"] == "Utile dopo la detrazione delle spese dal margine lordo"
    en = _descriptions(client, "en-US,en;q=0.9")
    assert en["NET_PROFIT"] == "Profit after expenses are deducted from gross profit"
    for table in (it, en):
        for code in _ZH:
            assert not re.search(_HAN, table[code]), (code, table[code])


@pytest.mark.parametrize("language", ["zh-CN", "en-US", "it-IT"])
def test_empty_period_description_is_localised(client, monkeypatch, language):
    _patch_seams(monkeypatch, [])
    assert set(_descriptions(client, language).values()) == {finance_locale.say("EMPTY_PERIOD", language)}


def test_missing_data_description_is_localised(client, monkeypatch):
    import re
    _patch_seams(monkeypatch, [
        {"amount": Decimal("1000"), "cost": None, "order_date": date(2026, 10, 20)},
    ])
    zh = _descriptions(client, "zh-CN")
    assert zh["GROSS_PROFIT"] == "所选期间缺少收入或成本数据，无法计算"
    it = _descriptions(client, "it-IT")
    assert it["GROSS_PROFIT"] == finance_locale.say("MISSING", "it-IT")
    assert not re.search(_HAN, it["GROSS_PROFIT"])


def test_catalogs_cover_the_same_keys():
    zh_keys = set(finance_locale._TEXTS["zh-CN"])
    for code in finance_locale._TEXTS:
        assert set(finance_locale._TEXTS[code]) == zh_keys
    from common.locale import LOCALES
    assert set(finance_locale._TEXTS) == set(LOCALES)


def test_profit_names_and_chart_labels_follow_accept_language(client, monkeypatch):
    _patch_seams(monkeypatch, _rows())
    zh = _finance_response(client, "zh-CN")
    it = _finance_response(client, "it-IT")

    assert [m["metricName"] for m in zh["metrics"]] == ["毛利额", "毛利率", "净利润", "净利率", "投入产出比"]
    assert [m["metricName"] for m in it["metrics"]] == [
        "Utile lordo", "Margine lordo", "Utile netto", "Margine netto", "Rapporto tra utile lordo e costi",
    ]
    for response, title, axes, series in (
        (zh, "利润趋势分析", ["金额", "毛利率(%)"], ["营业收入", "营业成本", "毛利额", "净利润", "毛利率"]),
        (it, "Analisi dell'andamento degli utili", ["Importo", "Margine lordo (%)"],
         ["Ricavi operativi", "Costi operativi", "Utile lordo", "Utile netto", "Margine lordo"]),
    ):
        chart = response["trendChart"]
        assert chart["title"] == title
        assert [axis["name"] for axis in chart["options"]["yAxis"]] == axes
        assert [line["name"] for line in chart["options"]["series"]] == series
    assert it["trendChart"]["data"] == zh["trendChart"]["data"]
    assert [m["value"] for m in it["metrics"]] == [m["value"] for m in zh["metrics"]]


def test_overview_keeps_chart_key_and_localizes_display_title(client, monkeypatch):
    _patch_seams(monkeypatch, _rows())
    monkeypatch.setenv("SMARTBI_GOLD_READ_PRIMARY_ENABLED", "false")
    zh = _finance_response(client, "zh-CN", "overview")["overview"]["charts"]
    it = _finance_response(client, "it-IT", "overview")["overview"]["charts"]
    assert list(it) == list(zh)
    assert zh["利润趋势分析"]["title"] == "利润趋势分析"
    assert it["利润趋势分析"]["title"] == "Analisi dell'andamento degli utili"


@pytest.mark.parametrize(("language", "cost_title", "aging_title"), [
    ("it-IT", "Analisi della struttura dei costi", "Distribuzione dei crediti per anzianità"),
    ("en-US", "Cost structure analysis", "Accounts receivable aging distribution"),
])
def test_overview_chart_titles_preserve_keys_and_values(client, monkeypatch, language, cost_title, aging_title):
    _patch_seams(monkeypatch, _rows(), {
        "COST": [{"material_cost": Decimal("125.50"), "labor_cost": Decimal("25")}],
        "AR": [{"receivable_amount": Decimal("320"), "collection_amount": Decimal("20"), "aging_days": 42}],
    })
    monkeypatch.setenv("SMARTBI_GOLD_READ_PRIMARY_ENABLED", "false")
    zh = _finance_response(client, "zh-CN", "overview")
    localized = _finance_response(client, language, "overview")
    keys = ["利润趋势分析", "成本结构分析", "应收账款账龄分布"]
    assert list(zh["overview"]["charts"]) == list(localized["overview"]["charts"]) == keys
    assert zh["costStructure"]["data"][0]["value"] == 125.5
    assert zh["receivableAging"]["data"][1]["amount"] == 300
    for field, key, title in (
        ("costStructure", keys[1], cost_title),
        ("receivableAging", keys[2], aging_title),
    ):
        assert zh[field]["title"] == key
        assert zh["overview"]["charts"][key] == zh[field]
        assert localized[field] == localized["overview"]["charts"][key] == {**zh[field], "title": title}
    for result in (zh, localized):
        assert [m["unit"] for m in result["profitMetrics"]] == ["元", "%", "元", "%", "%"]
    assert [m["value"] for m in localized["profitMetrics"]] == [m["value"] for m in zh["profitMetrics"]]


@pytest.mark.parametrize(("analysis_type", "expected_zh", "expected_it"), [
    ("receivable", [
        "尚未收回的应收账款总额", "已回款金额占应收总额的比例", "账龄超过30天的应收款占比",
        "账龄超过60天的应收款占比", "账龄超过90天的高风险应收款占比",
    ], [
        "Totale dei crediti ancora da incassare", "Quota dell'importo incassato sul totale dei crediti",
        "Quota dei crediti con anzianità superiore a 30 giorni", "Quota dei crediti con anzianità superiore a 60 giorni",
        "Quota dei crediti ad alto rischio con anzianità superiore a 90 giorni",
    ]),
    ("payable", ["尚未支付的应付账款总额", "平均付款周期"],
     ["Totale dei debiti ancora da pagare", "Tempo medio di pagamento"]),
    ("budget", ["实际支出占预算的比例", "实际支出与预算的差额", "预算差异占预算的比例", "剩余可用预算额度"],
     ["Quota del budget effettivamente spesa", "Differenza tra spesa effettiva e budget",
      "Scostamento in percentuale del budget", "Budget ancora disponibile"]),
])
def test_ar_ap_budget_descriptions_follow_accept_language(client, monkeypatch, analysis_type, expected_zh, expected_it):
    _patch_seams(monkeypatch, _rows())

    async def no_payables(*_args):
        return []

    monkeypatch.setattr(mod, "_query_finance_payable_data", no_payables)
    zh = _finance_response(client, "zh-CN", analysis_type)["metrics"]
    it = _finance_response(client, "it-IT", analysis_type)["metrics"]
    assert [m["description"] for m in zh] == expected_zh
    assert [m["description"] for m in it] == expected_it
    assert [(m["metricCode"], m["value"]) for m in it] == [(m["metricCode"], m["value"]) for m in zh]


@pytest.mark.parametrize("ledger,upload,expected,status", [
    (60, 100, 60, "OK"), (0, 100, 0, "OK"), (-5, 100, -5, "OK"),
    (60, None, 60, "OK"), ("empty", 100, 80, "OK"), ("empty", None, None, "EMPTY"),
    ("down", 100, None, "UNAVAILABLE"), ("empty", "down", None, "UNAVAILABLE"),
    (60, "down", 60, "OK"),
])
def test_ar_entry_selects_only_confirmed_source(client, monkeypatch, ledger, upload, expected, status):
    async def allow(request, spec):
        assert spec == "AR_AP"
        request.state.factory_id = "F006"
        request.state.ar_ledger = (
            {"status": "EMPTY", "asOf": "2026-12-14T01:00:00Z"} if ledger == "empty"
            else {"status": "UNAVAILABLE"} if ledger == "down"
            else {"status": "OK", "amount": ledger, "asOf": "2026-12-14T01:00:00Z"}
        )
        return True

    async def query(factory, kind, start, end):
        assert factory == "F006" and kind == "AR"
        if upload == "down":
            raise TimeoutError
        if upload is None:
            return []
        return mod._filter_to_latest_upload([
            {"upload_id": 1, "receivable_amount": 777},
            {"upload_id": 7, "receivable_amount": upload, "collection_amount": 20,
             "record_date": end, "aging_days": 42},
        ])

    monkeypatch.setattr(mod.insight_price_visibility, "can_view_insight_prices_for_spec", allow)
    monkeypatch.setattr(mod, "_query_finance_data", query)
    result = _finance_response(client, "zh-CN", "receivable")
    metric = result["metrics"][0]
    source = metric["arSource"]
    assert metric["value"] == expected
    assert source["status"] == status
    assert source["source"] == ("UPLOAD" if ledger == "empty" else "LEDGER")
    assert source["windowStart"] == "2025-11-30" and source["windowEnd"] == "2026-11-30"
    if upload == 100:
        assert source["uploadId"] == 7
        assert result["metrics"][1]["value"] == 20
        assert result["agingChart"]["data"][1]["amount"] == 80
    else:
        assert source["uploadStatus"] == ("UNAVAILABLE" if upload == "down" else "EMPTY")
        assert result["agingChart"] is result["trendChart"] is None
        assert result["metrics"][1]["value"] is None


@pytest.mark.parametrize("gold", [None, {"kpiCards": [], "charts": {}, "rankings": {}}])
@pytest.mark.asyncio
async def test_ar_gold_overview_even_when_gold_empty(monkeypatch, gold):
    from datetime import date

    async def summary(*args):
        return gold

    async def no_rows(*args):
        return []

    monkeypatch.setenv("SMARTBI_GOLD_READ_PRIMARY_ENABLED", "true")
    monkeypatch.setattr(mod, "_build_finance_overview_from_gold", summary)
    monkeypatch.setattr(mod, "_query_finance_data", no_rows)
    dates = mod.DateRange.custom(date(2024, 2, 1), date(2024, 2, 29))
    token = mod._current_ar.set(("F006", {"status": "OK", "amount": -2, "asOf": "2026-12-14T01:00:00Z"}))
    try:
        overview = await mod._get_finance_overview("F006", dates, show_ledger=True)
        card = overview["kpiCards"][0]
        assert card["key"] == "AR_BALANCE" and card["rawValue"] == -2
        assert card["arSource"]["windowStart"] == "2023-02-28"
        assert mod._balance("OTHER", "OK", 999)[1:3] == ("UNAVAILABLE", None)
    finally:
        mod._current_ar.reset(token)


@pytest.mark.asyncio
async def test_sparse_gold_keeps_its_cards_when_attaching_uploaded_ar(monkeypatch):
    from datetime import date

    async def summary(*args):
        return {"kpiCards": [{"key": "GOLD_ONLY"}]}

    async def rows(factory, kind, start, end):
        return [{"record_date": end, "receivable_amount": 100, "collection_amount": 20,
                 "customer_name": "A", "aging_days": 42, "upload_id": 7}]

    async def unexpected_legacy(*args, **kwargs):
        pytest.fail("successful Gold read fell back to legacy")

    monkeypatch.setenv("SMARTBI_GOLD_READ_PRIMARY_ENABLED", "true")
    monkeypatch.setattr(mod, "_build_finance_overview_from_gold", summary)
    monkeypatch.setattr(mod, "_query_finance_data", rows)
    monkeypatch.setattr(mod, "_build_finance_overview_legacy", unexpected_legacy)
    dates = mod.DateRange.custom(date(2024, 2, 1), date(2024, 2, 29))
    token = mod._current_ar.set(("F006", {"status": "EMPTY", "asOf": "2026-12-14T01:00:00Z"}))
    try:
        result = await mod._get_finance_overview("F006", dates, show_ledger=True)
        assert result["kpiCards"][0]["key"] == "GOLD_ONLY"
        assert next(c for c in result["kpiCards"] if c["key"] == "AR_BALANCE")["rawValue"] == 80
        assert result["charts"]["应收账款账龄分布"]
        assert result["rankings"]["overdue_customers"]
    finally:
        mod._current_ar.reset(token)

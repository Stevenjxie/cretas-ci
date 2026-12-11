"""B064: when the AI planner fails, the keyword fallback must not answer another metric.

ACC-C-1211-r2 (production, F006 finance): "2026年11月本厂的营业收入同比变化是多少？"
came back ``answered`` with output, good rate, inspection pass rate and purchase
quantity. The planner call had failed and the fallback picked the first four line
charts because the question says "变化" (a chart shape), with no match on revenue.

The catalogue below is the one that production request carried (chart metadata only),
and every case goes through ``conversation.plan`` with the provider failing.
"""
import pytest

from common.llm_router import LLMChainExhausted
from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401
from . import conversation
from .planner_catalog import rule_selection

_CATALOG_ROW_FIELDS = ("id", "familyId", "familyLabel", "domain", "sourceKey", "chartType", "unit", "priority")
_ROWS = (
    ("production.cost.unit@0785f07990fd", "production.cost.unit", "产品单位成本", "成本", "production", "bar_horizontal", "元/袋", "required"),
    ("production.production.heatmap@ca7e269056a4", "production.heatmap", "日期与维度产量", "生产", "production", "heatmap", "袋", "required"),
    ("production.production.heatmap@f1a9457e19c5", "production.heatmap", "日期与维度产量", "生产", "production", "heatmap", "盒", "required"),
    ("production.production.output@25918e3d5c7b", "production.output", "产量趋势", "生产", "production", "line", "袋", "required"),
    ("production.production.output@90d6832b82cd", "production.output", "产量趋势", "生产", "production", "line", "盒", "required"),
    ("production.production.plan@9d902153c982", "production.plan", "计划与实际产量", "生产", "production", "budget_comparison", "盒", "required"),
    ("production.production.plan@ade331c58a7d", "production.plan", "计划与实际产量", "生产", "production", "budget_comparison", "袋", "required"),
    ("production.production.products@0785f07990fd", "production.products", "产品产量", "生产", "production", "bar_horizontal", "袋", "required"),
    ("production.production.products@7159cff576c9", "production.products", "产品产量", "生产", "production", "bar_horizontal", "盒", "required"),
    ("production.production.quality@2fce4300e7c6", "production.quality", "生产良品率", "生产", "production", "bar", "%", "required"),
    ("production.production.quality@35f7834ddcee", "production.quality", "生产良品率", "生产", "production", "bar", "%", "required"),
    ("sales-sales-channel.finance.channel_analysis", "sales-sales-channel.finance.channel_analysis", "渠道分析", "财务", "sales-sales_channel", "channel_analysis", "", "required"),
    ("sales-sales-channel.finance.kpi_scorecard", "sales-sales-channel.finance.kpi_scorecard", "关键指标记分卡", "财务", "sales-sales_channel", "kpi_scorecard", "", "required"),
    ("production.production.quality-trend@25918e3d5c7b", "production.quality-trend", "生产良品率", "质量", "production", "line", "%", "required"),
    ("production.production.quality-trend@90d6832b82cd", "production.quality-trend", "生产良品率", "质量", "production", "line", "%", "required"),
    ("production.quality.counts@0785f07990fd", "production.quality.counts", "不良排名", "质量", "production", "bar_horizontal", "%", "required"),
    ("production.quality.counts@7159cff576c9", "production.quality.counts", "不良排名", "质量", "production", "bar_horizontal", "%", "required"),
    ("quality.quality.counts@239e2e942d0f", "quality.counts", "不良排名", "质量", "quality", "bar_horizontal", "%", "required"),
    ("quality.quality.defect@ca35088cfd4e", "quality.defect", "检验不良率", "质量", "quality", "bar", "%", "required"),
    ("quality.quality.pass@ca35088cfd4e", "quality.pass", "检验合格率", "质量", "quality", "bar", "%", "required"),
    ("quality.quality.time-trend@d4b44910bf61", "quality.time-trend", "检验合格率", "质量", "quality", "line", "%", "required"),
    ("purchase.purchase.price@1d743f0880c8", "purchase.price", "原料采购加权单价", "采购", "purchase", "bar_horizontal", "元/个", "required"),
    ("purchase.purchase.price@4a707f38c725", "purchase.price", "原料采购加权单价", "采购", "purchase", "bar_horizontal", "元/kg", "required"),
    ("purchase.purchase.quantity@a41028a0d49b", "purchase.quantity", "采购入库数量", "采购", "purchase", "line", "个", "required"),
    ("purchase.purchase.quantity@edd85cf9aff8", "purchase.quantity", "采购入库数量", "采购", "purchase", "line", "kg", "required"),
    ("purchase.purchase.suppliers@c7e58cf9c49d", "purchase.suppliers", "供应商入库金额", "采购", "purchase", "pareto", "元", "required"),
    ("purchase.purchase.suppliers@d51012a71ba3", "purchase.suppliers", "供应商入库金额", "采购", "purchase", "bar_horizontal", "元", "required"),
    ("purchase.purchase.trend@3b11b488f653", "purchase.trend", "采购入库金额趋势", "采购", "purchase", "line", "元", "required"),
    ("sales-sku.sales.sku:bar_horizontal", "sales-sku.sales.sku", "SKU销售金额（逐单对账）", "销售", "sales-sku", "bar_horizontal", "元", "required"),
    ("sales.sales.customer:bar_horizontal", "sales.customer", "客户销售金额", "销售", "sales", "bar_horizontal", "元", "required"),
    ("sales.sales.trend@3b11b488f653", "sales.trend", "销售金额趋势", "销售", "sales", "line", "元", "required"),
    ("purchase-batch-lineage.purchase.inventory@11bab7e8abac", "purchase-batch-lineage.purchase.inventory", "采购入库与批次库存", "库存", "purchase-batch-lineage", "bar", "kg", "optional"),
    ("purchase-batch-lineage.purchase.inventory@2a45b752d47c", "purchase-batch-lineage.purchase.inventory", "采购入库与批次库存", "库存", "purchase-batch-lineage", "bar", "个", "optional"),
    ("production.production.output@af24ebb48ab5", "production.output", "产量趋势", "生产", "production", "area", "盒", "optional"),
    ("production.production.output@d98000388dbf", "production.output", "产量趋势", "生产", "production", "area", "袋", "optional"),
    ("production.production.plan-rate@0e185019e968", "production.plan-rate", "累计计划达成率", "生产", "production", "gauge", "%", "optional"),
    ("production.production.plan-rate@9595007124c3", "production.plan-rate", "累计计划达成率", "生产", "production", "gauge", "%", "optional"),
    ("production.production.plan@5f637f7830aa", "production.plan", "计划与实际产量", "生产", "production", "combination", "盒", "optional"),
    ("production.production.plan@86aefda12d4e", "production.plan", "计划与实际产量", "生产", "production", "bullet", "袋", "optional"),
    ("production.production.plan@cb822b19c1af", "production.plan", "计划与实际产量", "生产", "production", "combination", "袋", "optional"),
    ("production.production.plan@ce268ffb594c", "production.plan", "计划与实际产量", "生产", "production", "bullet", "盒", "optional"),
    ("wip-plan-flow.plan-flow:sankey@131ed734290d", "wip-plan-flow.plan-flow", "普通Web在制过账流", "生产", "wip-plan-flow", "sankey", "kg", "optional"),
    ("sales.sales.trend@647686d95893", "sales.trend", "销售金额趋势", "销售", "sales", "area", "元", "optional"),
)
CATALOG = [{**dict(zip(_CATALOG_ROW_FIELDS, row)), "metric": row[0].split("@")[0]} for row in _ROWS]
BY_ID = {item["id"]: item for item in CATALOG}
REVENUE_YOY = "2026年11月本厂的营业收入同比变化是多少？"
# What production returned for REVENUE_YOY before the fix.
WRONG_ANSWER = [
    "production.production.output@25918e3d5c7b",
    "production.production.quality-trend@25918e3d5c7b",
    "quality.quality.time-trend@d4b44910bf61",
    "purchase.purchase.quantity@a41028a0d49b",
]


@pytest.fixture
def failing_planner(monkeypatch, analysis_cache):
    conversation.clear_contexts()
    attempts = []

    def install(error="fixture: timeout"):
        async def fail(_slot, payload, **_kwargs):
            attempts.append(payload)
            raise LLMChainExhausted("chart", [error])

        monkeypatch.setattr("common.llm_router.call_chain", fail)
        return attempts

    yield install
    conversation.clear_contexts()


def test_catalogue_is_the_production_one():
    assert len(CATALOG) == 43 and len(BY_ID) == 43
    assert all(chart_id in BY_ID for chart_id in WRONG_ANSWER)
    # No revenue or year-on-year candidate exists, so nothing here can answer REVENUE_YOY.
    assert not any("营业收入" in item["familyLabel"] or "同比" in item["familyLabel"] for item in CATALOG)


@pytest.mark.asyncio
@pytest.mark.parametrize("error", ["fixture: timeout", "fixture: invalid_planner selection count invalid"])
async def test_revenue_year_on_year_is_not_answered_with_other_metrics(failing_planner, error):
    attempts = failing_planner(error)
    selected, mode = await conversation.plan(REVENUE_YOY, CATALOG, factory_id="F006")
    assert len(attempts) == 1  # the provider was asked and failed: this is the fallback path
    assert selected == []
    assert mode["mode"] == "unavailable", mode


@pytest.mark.asyncio
@pytest.mark.parametrize(("question", "first", "label"), [
    ("2026年11月产量变化", "production.production.output@25918e3d5c7b", "产量"),
    ("销售金额趋势怎么样", "sales.sales.trend@3b11b488f653", "销售金额"),
    ("采购入库金额每天的变化", "purchase.purchase.trend@3b11b488f653", "采购入库金额"),
])
async def test_fallback_still_answers_a_metric_the_catalogue_has(failing_planner, question, first, label):
    attempts = failing_planner()
    selected, mode = await conversation.plan(question, CATALOG, factory_id="F006")
    assert len(attempts) == 1
    assert mode["mode"] == "rule", mode
    assert selected[0] == first
    assert label in BY_ID[selected[0]]["familyLabel"]
    # Every selected chart shares a word of the asked metric; the shape alone admits none.
    question_pairs = {question[i:i + 2] for i in range(len(question) - 1)} - {"趋势", "变化", "每天"}
    for chart_id in selected:
        item = BY_ID[chart_id]
        text = item["familyLabel"] + item["domain"]
        assert any(pair in text for pair in question_pairs), (question, chart_id)


@pytest.mark.parametrize("question", [
    REVENUE_YOY,
    "同比变化是多少",
    "最近趋势怎么样",
    "每天的变化",
    "排名前几的是哪几个",
])
def test_shape_only_questions_select_nothing(question):
    assert rule_selection(question, CATALOG, set(), 4) == []

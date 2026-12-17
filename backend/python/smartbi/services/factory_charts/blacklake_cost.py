"""Expose authorized Blacklake work-order cost to the existing chart planner."""
from datetime import datetime, timedelta, timezone
import logging

import pandas as pd

from smartbi.services import external_production
from smartbi.services.external_production import load_external_cost

from . import cost_scope
from .blacklake_alias import with_alias
from .engine import Dataset, series_candidate
from .metrics import Series, number

SOURCE_KEY = "blacklake-cost"
SOURCE_LABEL = "黑湖工单成本"
ISSUE_SOURCE_KEY = "blacklake-material-issue"
_LIMITS = [
    "按黑湖工单成本日期汇总，不含制费",
    "缺价和待核领料行不计入领料金额，有产出的零单价工单不计入平均单位成本",
    "趋势排除含负材料或负总成本的日期，产品对比排除含该类工单的产品",
    "仅包含有黑湖总成本的工单",
]
logger = logging.getLogger(__name__)


def _hidden_gap(key, title, access):
    if access.reason == cost_scope.REASON_DENIED:
        message = "成本金额需财务权限，已隐藏"
    elif access.is_unavailable:
        message = cost_scope.UNVERIFIED_MESSAGE
    else:
        message = "当前成本授权未覆盖全部黑湖工单，成本金额已隐藏"
    return {"id": key + ".cost-authorization", "source": key, "title": title, "missing": [message]}


async def load_issues(factory_id, start, end, auth_request):
    """Expose dated issue facts only to roles with full cost access."""
    try:
        access = await cost_scope.resolve_cost_scope(auth_request, factory_id, [])
        if not access.is_full:
            return None, _hidden_gap(ISSUE_SOURCE_KEY, "黑湖领料", access)
        data = await load_external_cost(factory_id, start, end, configured_source=True)
        if not data:
            return None, None
        rows = [row for row in data.issues if row['issue_date'] is not None
                and (start is None or row['issue_date'] >= start)
                and (end is None or row['issue_date'] <= end)]
        if not rows:
            return None, None
        return issue_dataset(rows), None
    except Exception:
        logger.warning("Blacklake material issue source unavailable", exc_info=True)
        return None, {"source": "黑湖领料", "message": "暂时无法核实或读取本厂黑湖领料"}


def issue_dataset(rows):
    frame = pd.DataFrame([dict(日期=r['issue_date'].isoformat(), 物料编码=r['material_code'],
                               物料=r['material_name'], 单位=r['unit'], 数量=r['quantity'],
                               领料金额=r['issue_cost']) for r in rows])
    return Dataset(frame, f"{ISSUE_SOURCE_KEY} · 黑湖领料", financial=True, currency="CNY")


def build_issues(dataset):
    frame = dataset.frame
    if frame['数量'].isna().any():
        return [], [{"id": "material-issue.incomplete", "title": "黑湖领料金额排行",
                     "missing": ["所选期间领料数量不完整，无法可靠汇总"]}]
    grouped = frame.groupby(['物料编码', '物料', '单位'], dropna=False, sort=True)[['数量', '领料金额']].sum(min_count=1)
    grouped = grouped[grouped['领料金额'].notna()]
    ranked = sorted(grouped.iterrows(), key=lambda item: (-item[1]['领料金额'], str(item[0])))
    if not ranked:
        return [], []
    points = [(f"{name or code}（{qty['数量']:,.2f} {unit}）", float(qty['领料金额']))
              for (code, name, unit), qty in ranked]
    candidate = series_candidate(Series('material-issue.amount.ranking', '领料金额按物料排行',
                                         '成本', '元', points, dataset.source), 'bar_horizontal')
    candidate['kpis'] = [{'label': label, 'value': f'{amount:,.2f}', 'unit': '元'}
                         for label, amount in points[:3]]
    with_alias(candidate, 'material-issue.amount.ranking')
    candidate['engine'] = {'pointDrilldown': False}
    candidate['findings']['limitations'] = ['按领料日期、物料编码及单位汇总；不同单位不合并数量']
    missing = int(frame['领料金额'].isna().sum())
    if missing:
        candidate['findings']['limitations'].append(f'按已记录金额排名；{missing} 条领料缺金额，未计入金额，排名可能不完整')
    return [candidate], []


async def load(factory_id, start, end, auth_request, *, configured_source=False):
    try:
        access = await cost_scope.resolve_cost_scope(auth_request, factory_id, [])
        if not access.is_full:
            # A hidden notice must not reveal which dates have work orders. On the
            # generic dashboard only check integration status, never the cost facts.
            if not configured_source and not await external_production.has_configured_blacklake(factory_id):
                return None, None
            return None, _hidden_gap(SOURCE_KEY, SOURCE_LABEL, access)
        data = (await load_external_cost(factory_id, start, end, configured_source=True)
                if configured_source else await load_external_cost(factory_id, start, end))
        if not data or not data.work_orders:
            return None, None
    except Exception:
        logger.warning("Blacklake cost chart source unavailable", exc_info=True)
        return None, {"source": "外部工单成本", "message": "暂时无法核实或读取本厂外部工单成本"}

    return dataset_for(data.work_orders, data.snapshots.get("project_cost")), None


def dataset_for(orders, collected):
    timestamp = f" · 快照采集 {collected.astimezone(timezone.utc).isoformat(timespec='minutes')}" if collected else ""
    freshness = " · 数据未更新" if collected and datetime.now(timezone.utc) - collected > timedelta(hours=36) else ""
    frame = pd.DataFrame([
        {
            "日期": row["cost_date"].isoformat(),
            "产品ID": f"blacklake:{row['product_code']}",
            "产品编码": row["product_code"],
            "产品": row["product_name"] or row["product_code"],
            "工单": row.get("work_order_code"),
            "产量单位": row.get("output_unit"),
            "生产数量": row.get("output_qty"),
            "总成本": row["total_cost"],
            "材料成本": row.get("material_cost"),
            "人工成本": row.get("labor_cost"),
            "负单价剔除": bool(row.get("cost_unreliable")),
            "原总成本": row.get("raw_total_cost"),
            "原材料成本": row.get("raw_material_cost"),
            "原人工成本": row.get("raw_labor_cost"),
            "负成本": (row["material_cost"] or 0) < 0 or (row["total_cost"] or 0) < 0,
        }
        for row in orders
    ])
    return Dataset(frame, f"{SOURCE_KEY} · {SOURCE_LABEL}{timestamp}{freshness}", financial=True, currency="CNY")


def build(dataset):
    frame = dataset.frame
    candidates = []
    gaps = []
    for column, key, label in (("总成本", "work-order-total.total", "工单总成本"),
                               ("材料成本", "work-order-material.total", "工单材料成本"),
                               ("人工成本", "work-order-labor.total", "工单人工成本")):
        if column not in frame:
            continue
        totals = frame[column].dropna()
        if not totals.empty:
            total = Series(key, f"黑湖{label}合计", "成本", "元", [(f"{label}合计", float(totals.sum()))],
                           dataset.source, "nonadditive")
            notes = ["按工单成本日期筛选，计入已记录的负金额，不含制费"]
            if "负单价剔除" in frame:
                excluded = frame.loc[frame["负单价剔除"], f"原{column}"]
                if not excluded.empty:
                    amount = "未知" if excluded.isna().any() else f"{excluded.sum():,.2f} 元"
                    notes.append(f"剔除 {len(excluded)} 张工单，领料行数量为正、单价为负，剔除金额 {amount}")
            candidates.append(point_candidate(total, "bar_horizontal", f"{label}合计，单一汇总值", notes))
    for column, key, title, kind in (
        ("日期", "trend", "黑湖每日工单总成本趋势", "line"),
        ("产品编码", "product", "黑湖产品工单总成本对比", "bar_horizontal"),
    ):
        excluded = set(frame.loc[frame["负成本"], column])
        rows = frame.loc[~frame[column].isin(excluded) & frame["总成本"].notna()]
        points = []
        for identity, group in rows.groupby(column, sort=True):
            name = group["产品"].iloc[0]
            label = f"{name} · {identity}" if column == "产品编码" and name != identity else identity
            points.append((label, float(group["总成本"].sum())))
        if not points:
            gap = ("所选记录涉及负材料成本或负工单总成本，排除后无可分析数据"
                   if excluded else "所选工单未提供黑湖总成本")
            gaps.append({"id": f"work-order-total.{key}", "title": title, "missing": [gap]})
            continue
        if len(points) >= 2:
            series = Series(f"work-order-total.{key}", title, "成本", "元", points, dataset.source,
                            metric_name="黑湖工单总成本")
            dimension = "按产品分别对比工单总成本" if key == "product" else "按日查看工单总成本趋势"
            candidates.append(point_candidate(series, kind, dimension, _LIMITS))
    candidates.extend(build_output(frame, dataset.source))
    return candidates, gaps


def point_candidate(series, kind, description, limitations):
    """Keep ordered point facts and the series summary available to the analysis route."""
    candidate = series_candidate(series, kind)
    candidate["aiMetric"] = description
    with_alias(candidate, series.key)
    candidate["engine"] = {"pointDrilldown": False}
    candidate["findings"] = {"limitations": list(limitations)}
    if candidate["kpis"]:
        candidate["summaryKpis"] = candidate["kpis"]
        candidate["findings"]["attention"] = series.findings(include_summary=False)["attention"]
    candidate["kpis"], candidate["pointSummary"] = point_facts(series, kind)
    return candidate


MAX_POINT_FACTS = 8


def point_facts(series, kind):
    """Facts that speak for the whole chart, never for its first rows in storage order.

    A category chart is read from high to low. A dated chart is read in date
    order; when it has more days than fit, its ends and extremes stand in for
    the series. ``pointSummary`` states how many points exist and how they
    were chosen, so an answer cannot pass a slice off as the full result.
    """
    points = list(series.points)

    def fact(label, value):
        return {"label": label, "value": series.display(value), "unit": series.unit}

    if kind in ("line", "area"):
        if len(points) <= MAX_POINT_FACTS:
            return [fact(*point) for point in points], {"count": len(points), "order": "time"}
        high = max(points, key=lambda point: point[1])
        low = min(points, key=lambda point: point[1])
        # Fixed order (earliest, latest, highest, lowest); labels stay plain dates for every locale.
        return ([fact(*point) for point in (points[0], points[-1], high, low)],
                {"count": len(points), "order": "digest"})
    ordered = sorted(points, key=lambda point: -point[1])  # stable: equal values keep source order
    return ([fact(*point) for point in ordered[:MAX_POINT_FACTS]],
            {"count": len(points), "order": "desc"})


def build_output(frame, source):
    if not {"工单", "产量单位", "生产数量"}.issubset(frame.columns):
        return []
    rows = frame.dropna(subset=["工单", "产量单位", "生产数量"]).copy()
    rows = rows[rows["工单"].ne("") & rows["产量单位"].ne("")]
    rows["生产数量"] = rows["生产数量"].map(number)
    rows = rows[rows["生产数量"].ge(0)]
    candidates = []
    count = frame["工单"].replace("", None).nunique()
    if count:
        series = Series("work-order.count", "黑湖工单数", "生产", "单", [("工单数", count)], source, "nonadditive")
        candidates.append(point_candidate(series, "bar_horizontal", "工单张数，按工单编号去重",
                                          ["按黑湖工单成本日期筛选"]))
    complete = frame[["总成本", "生产数量", "产量单位"]].notna().all(axis=None) and frame["产量单位"].ne("").all()
    if complete:
        groups = frame.groupby("产量单位")[["总成本", "生产数量"]].sum()
        if groups["生产数量"].gt(0).all():
            for unit, amounts in groups.iterrows():
                series = Series(f"work-order.unit-cost@{unit}", f"工单单位成本（{unit}）", "成本", f"元/{unit}",
                                [("工单单位成本", float(amounts["总成本"] / amounts["生产数量"]))],
                                source, "nonadditive", quantity_places=4)
                candidates.append(point_candidate(series, "bar_horizontal", "工单单位成本，工单总成本除以实际产出量",
                                                  ["按产出单位单独计算，计入冲销工单，不含制费"]))
    for unit, group in rows.groupby("产量单位"):
        amounts = group.groupby("工单")["生产数量"].sum()
        ordered = amounts.sort_values(ascending=False, kind="stable")
        limits = ["使用黑湖工单实际产出数量，按工单成本日期筛选，按原单位分别统计；缺数量或单位的工单未计入"]
        for key, title, points, description in (
            ("ranking", "工单生产数量降序", list(ordered.head(100).items()), "按工单实际生产数量降序排序，同单位分别排名"),
            ("total", "工单生产数量合计", [("生产数量合计", amounts.sum())], "工单实际生产数量合计，同单位分别汇总"),
        ):
            series = Series(f"work-order-output.{key}@{unit}", f"{title}（{unit}）", "生产", unit,
                            points, source, "nonadditive")
            chart_limits = [*limits, "按产量降序显示前100个工单"] if key == "ranking" and len(ordered) > 100 else limits
            candidates.append(point_candidate(series, "bar_horizontal", description, chart_limits))
    return candidates

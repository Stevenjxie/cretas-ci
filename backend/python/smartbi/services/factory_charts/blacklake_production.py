"""Blacklake candidates keep production stages and units explicitly scoped."""
from datetime import timezone
import logging

import pandas as pd

from smartbi import config
from smartbi.gold.external_production_etl import DEMO_FACTORY_PREFIX
from smartbi.services.external_production import (
    FINISHED_PROCESS,
    SOURCE_KEY,
    SOURCE_LABEL,
    UNAVAILABLE_MESSAGE,
    defect_rate,
    load_external_production,
)

from .engine import Dataset, series_candidate
from .metrics import Series
from .blacklake_alias import with_alias
from .blacklake_cost import point_candidate

STAGE_GOOD_SUFFIX = "良品数量"
STAGE_DEFECT_SUFFIX = "不良数量"
_STAGE_SCOPE ="工序单独统计；同一批物料经过多个工序时，各工序的产量不相加"
logger = logging.getLogger(__name__)


class SourceEligibilityUnavailable(RuntimeError):
    """The tenant's external production source could not be verified."""


async def _has_blacklake_snapshot(factory_id: str) -> bool:
    """Verify active authorization and snapshots in the Cretas source."""
    pool = await config.get_cretas_pool()
    if pool is None:
        raise RuntimeError("Cretas source pool unavailable")
    async with pool.acquire() as conn:
        return await conn.fetchval(
            """SELECT EXISTS (
                   SELECT 1 FROM external_source_snapshots AS s
                   JOIN factory_external_integrations AS i
                     ON i.factory_id = s.factory_id AND i.external_system = s.external_system
                   WHERE s.factory_id = $1 AND s.external_system = 'blacklake'
                     AND s.dataset = 'report_output' AND i.status = 'ACTIVE'
               )""",
            factory_id,
        )


async def load(factory_id, request):
    from .sources import dates

    if factory_id.startswith(DEMO_FACTORY_PREFIX):
        return None, None
    try:
        has_snapshot = await _has_blacklake_snapshot(factory_id)
    except Exception as exc:
        logger.warning("External production source discovery failed for %s", factory_id, exc_info=True)
        raise SourceEligibilityUnavailable from exc
    if not has_snapshot:
        return None, None

    start, end = dates(request)
    try:
        data = await load_external_production(factory_id, start, end)
    except ValueError as exc:
        return None, {"source": SOURCE_LABEL, "message": str(exc)}
    except Exception:
        return None, {"source": SOURCE_LABEL, "message": "黑湖生产数据读取失败，请重试"}
    if data is None:
        return None, None
    return dataset_for(data, data.rows), None


def dataset_for(data, rows):
    collected = data.collected_at.astimezone(timezone.utc).isoformat(timespec="minutes")
    freshness = " · 数据未更新" if data.stale else ""
    source = f"{SOURCE_KEY} · {SOURCE_LABEL}生产报工 · 快照采集 {collected}{freshness}"
    frame = pd.DataFrame([
        {
            "日期": row["report_date"].isoformat(),
            # External SKU codes belong to their source's namespace.
            "产品ID": f"blacklake:{row['product_code']}" if row["product_code"] else None,
            "产品": row["product_name"] or row["product_code"] or None,
            "产品编码": row["product_code"],
            "工序": row["process_name"],
            "单位": row["unit"],
            "良品数": float(row["good_qty"]),
            "不良数": float(row["defect_qty"]),
        }
        for row in rows
    ], columns=["日期", "产品ID", "产品", "产品编码", "工序", "单位", "良品数", "不良数"])
    return Dataset(frame, source)


def report_scope(datasets, scoped_datasets):
    """Distinguish a successful empty report from an unavailable source."""
    prefix = SOURCE_KEY + " · "
    if not any(dataset.source.startswith(prefix) for dataset in datasets):
        return None
    return {"stages": sorted({
        stage for dataset in scoped_datasets if dataset.source.startswith(prefix)
        for stage in dataset.frame["工序"] if stage
    })}


def build(dataset):
    frame = dataset.frame
    candidates = []
    gaps = [{"id": "inputs", "title": "黑湖出成率和生产成本", "missing": [UNAVAILABLE_MESSAGE]}]

    def add(key, title, unit, points, kind, *, scope, source_unit=None,
            aggregate="sum", weights=(None, None), metric_name=None):
        if not points:
            return
        series = Series(key, title, "生产", unit, points, dataset.source, aggregate, *weights,
                        metric_name=metric_name)
        candidate = series_candidate(series, kind)
        if key.startswith("finished.defects@") and all(value == 0 for _, value in points):
            candidate["findings"]["attention"] = [f"有记录的 {len(points)} 天不良数量全部为 0"]
        if key.startswith("process.defects@"):
            candidate['aiMetric'] = '全部工序的不良数量明细；未指定工序时用于查询不良有哪些，逐工序列示，不跨工序相加'
            nonzero = [(stage, value) for stage, value in points if value != 0]
            zeros = len(points) - len(nonzero)
            candidate['kpis'] = [{'label': f'{stage}{STAGE_DEFECT_SUFFIX}', 'value': series.display(value), 'unit': unit}
                                 for stage, value in nonzero]
            if zeros:
                candidate['kpis'].append({'label': '不良数量为零的其余工序', 'value': str(zeros), 'unit': '道'})
        elif key.startswith("finished.defects@"):
            candidate['aiMetric'] = '仅成品入库工序的每日不良数量，不包含其他工序'
        elif key.startswith("process.good@"):
            candidate['aiMetric'] = '全部工序的良品数量明细；问某个工序（如分切、包装）的良品数量或产出时选择此项，逐工序列示，不跨工序相加'
            candidate['kpis'] = [{'label': f'{stage}{STAGE_GOOD_SUFFIX}', 'value': series.display(value), 'unit': unit}
                                 for stage, value in points]
        elif key.startswith("finished.good@"):
            candidate['aiMetric'] = '仅成品入库工序的每日良品数量，只有问题明确限定成品入库时选择，不包含其他工序'
        elif key.startswith("finished.defect_rate@"):
            candidate = point_candidate(series, kind, '成品入库每日不良率趋势，逐日展示',
                                        [scope, '缺报工或分母为零的日期无不良率'])
        with_alias(candidate, key)
        candidate["engine"] = {"pointDrilldown": False}
        if source_unit:
            candidate["engine"]["sourceQuantityUnit"] = source_unit
            candidate["title"] = f"{title}（{source_unit}）"
        # series_candidate may already carry a limitation (e.g. the missing-day note on
        # line charts); setdefault would then drop the scope and missing-input notes.
        if not key.startswith("finished.defect_rate@"):
            existing = candidate["findings"].get("limitations", [])
            candidate["findings"]["limitations"] = [
                *(item for item in (scope, _STAGE_SCOPE, UNAVAILABLE_MESSAGE) if item not in existing), *existing]
        candidates.append(candidate)

    for unit, unit_rows in frame[frame["单位"].ne("")].groupby("单位"):
        # Separate stage comparison: the points are comparable within a unit,
        # but summing across stages would count some production more than once.
        stages = unit_rows[unit_rows["工序"].ne("")].groupby("工序")[["良品数", "不良数"]].sum(numeric_only=False)
        for metric, key in (("良品数", "good"), ("不良数", "defects")):
            add(f"process.{key}@{unit}", f"按工序{metric}", unit,
                [(stage, float(qty)) for stage, qty in stages[metric].items()],
                "bar_horizontal", scope="按相同单位比较各工序", aggregate="nonadditive")
        add(f"process.defect_rate@{unit}", "按工序报工不良率", "%",
            [(stage, float(rate)) for stage, row in stages.iterrows()
             if (rate := defect_rate(row["良品数"], row["不良数"])) is not None],
            "bar_horizontal", scope=f"按 {unit} 计算各工序的不良÷（良品＋不良）", source_unit=unit,
            aggregate="nonadditive")

        finished = unit_rows[unit_rows["工序"].eq(FINISHED_PROCESS)]
        if finished.empty:
            continue
        daily = finished.groupby("日期")[["良品数", "不良数"]].sum(numeric_only=False)
        for metric, key in (("良品数", "good"), ("不良数", "defects")):
            add(f"finished.{key}@{unit}", f"成品入库每日{metric}", unit,
                [(day, float(qty)) for day, qty in daily[metric].items()],
                "line", scope="仅纳入成品入库工序的报工", metric_name=f"成品入库{metric}")
        if not daily.empty:
            good, defect = daily["良品数"].sum(), daily["不良数"].sum()
            add(f"finished.defect_rate@{unit}", "成品入库报工不良率趋势", "%",
                [(day, float(rate)) for day, row in daily.iterrows()
                 if (rate := defect_rate(row["良品数"], row["不良数"])) is not None],
                "line", scope=f"仅纳入成品入库工序，按 {unit} 计算不良÷（良品＋不良）", source_unit=unit,
                aggregate="ratio", weights=(float(defect), float(good + defect)), metric_name="成品入库报工不良率")
            if (rate := defect_rate(good, defect)) is not None:
                series = Series(f"finished.defect_rate.total@{unit}", f"成品入库总体不良率（{unit}）", "质量", "%",
                                [("成品入库总体不良率", float(rate))], dataset.source, "nonadditive")
                candidate = point_candidate(series, "bar_horizontal", "成品入库整段总体不良率，单一汇总值",
                                            [f"仅纳入成品入库工序，按 {unit} 计算不良÷（良品＋不良）"])
                candidate["engine"]["sourceQuantityUnit"] = unit
                candidates.append(candidate)

        ranking = finished[finished["产品编码"].ne("")].groupby("产品编码")["良品数"].sum(numeric_only=False)
        names = finished.groupby("产品编码")["产品"].first()
        points = [(f"{names[code]} · {code}" if names[code] != code else code, float(qty))
                  for code, qty in ranking.sort_values(ascending=False, kind="stable").items()]
        add(f"finished.ranking@{unit}", "成品入库良品排行", unit, points, "bar_horizontal",
            scope="按产品编码汇总成品入库良品；无编码记录不参与排行", metric_name="成品入库良品数")
        product_rows = finished[finished["产品编码"].ne("")].groupby("产品编码")[["良品数", "不良数"]].sum()
        rates = []
        for code, row in product_rows.iterrows():
            # Keep the same valid denominator as the report's defect-rate calculation.
            rate = defect_rate(row["良品数"], row["不良数"])
            if rate is not None and 0 <= rate <= 100:
                label = f"{names[code]} · {code}" if names[code] != code else code
                rates.append((label, 100.0 - float(rate)))
        if rates:
            rates.sort(key=lambda item: (-item[1], item[0]))
            series = Series(f"finished.good_rate.ranking@{unit}", f"产品良品率降序（{unit}）", "质量", "%",
                            rates[:100], dataset.source, "nonadditive")
            limits = [f"仅成品入库报工，按产品编码汇总后以良品数÷（良品数＋不良数）计算；按 {unit} 分开排序"]
            if len(rates) > 100:
                limits.append("按良品率降序显示前100个产品")
            candidate = point_candidate(series, "bar_horizontal", "产品良品率降序排序，成品入库报工的通过比例", limits)
            candidate["engine"]["sourceQuantityUnit"] = unit
            candidates.append(candidate)
    if frame["单位"].eq("").any():
        gaps.append({"id": "unit", "title": "黑湖报工单位", "missing": ["未登记单位的记录不参与数量汇总"]})
    return candidates, gaps

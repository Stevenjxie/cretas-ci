from __future__ import annotations
"""
Cross-Sheet Aggregator Service

Aggregates data across multiple uploaded sheets for comprehensive analysis:
1. Fetches data from PostgreSQL for each upload
2. Extracts key numeric KPIs per sheet
3. Builds comparison charts (bar chart of KPIs across sheets)
4. Calls LLM for cross-sheet AI insights
"""
import logging
from common.process_secret_harness import with_process_secret_harness
from typing import Any, Dict, List, Optional

import httpx
import numpy as np
import pandas as pd

from smartbi.services.insights.plain_analysis import business_text, commentary
from smartbi.services.insights.sheet_facts import is_rate, sheet_facts
from config import get_settings
from common.utils.llm_limiter import llm_rate_limit
from common.smartbi_analysis_cache import AnalysisScope, analysis_result, result_key
from smartbi.services.insight_price_visibility import OPERATING_MEASURE

logger = logging.getLogger(__name__)

# B150 (2026-12-09): hidden price tier sees only operating measures (same projection
# as restricted general analysis); summaries that still carry an amount are withheld.
RESTRICTED_SUMMARY = "本次按价格权限仅分析非金额经营数据，金额类指标不显示。"
RESTRICTED_SUMMARY_EMPTY = "当前价格权限下暂无可分析的非金额经营数据。"


def _restricted_sheets(all_sheet_data: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
    from smartbi.api.chat import _restricted_operating_rows

    projected = []
    for sheet in all_sheet_data:
        rows = _restricted_operating_rows(sheet.get("data") or [], sample_only=False)
        if rows:
            projected.append({**sheet, "data": rows})
    return projected


def _carries_amount(text) -> bool:
    from smartbi.services.insight_price_visibility import contains_amount, contains_amount_label

    value = str(text or "")
    return contains_amount_label(value) or contains_amount(value)


QUANTITY_SYSTEM_PROMPT = (
    "你是一个食品加工企业的生产经营分析师，只依据给出的数量类指标做跨报表横向对比。"
    "回答要简洁、结构清晰、有数据支撑。"
)


def _quantity_only_prompt(kpi_overview: str) -> str:
    """BI-PRICE-R2 L3: prompt for callers without price permission (quantities only)."""
    return f"""你正在为管理层撰写各分部/区域的横向对比分析。下面只有数量类经营指标（如数量、产量、销量、订单数），没有任何价格或金额数据。

## 各报表数量指标

{kpi_overview}

## 分析要求（严格遵守）

1. 摘要（1-2句，含关键数量）
2. 各分部按数量指标排序，标注最高和最低的分部及差距（数量或百分比）
3. 关键发现：数量差异明显或异常的分部，每条含具体数量
4. 改进建议：按优先级排序，只基于数量指标

只使用上面给出的数量指标。不要估算、推测或提及任何金额、收入、成本、利润、毛利或价格。
请用中文回答，控制在 500 字以内。"""


class CrossSheetAggregator:
    """Aggregates and analyzes data across multiple sheets"""

    def __init__(self):
        self.settings = get_settings()

    @property
    def client(self) -> httpx.AsyncClient:
        from common.llm_client import get_llm_http_client
        return get_llm_http_client()

    async def aggregate(
        self,
        upload_ids: List[int],
        sheet_names: List[str],
        factory_id: str = "F001",
        *,
        cache_scope: AnalysisScope | None = None,
        can_view_prices: bool = False,
    ) -> Dict[str, Any]:
        """
        Main aggregation entry point.

        Args:
            upload_ids: List of upload IDs to analyze
            sheet_names: Display names for each sheet
            factory_id: Factory ID for database queries

        Returns:
            Dict with kpiComparison, charts, aiSummary
        """
        try:
            # 1. Fetch data for each upload, tracking failures
            all_sheet_data: List[Dict[str, Any]] = []
            fetch_errors: List[Dict[str, Any]] = []
            for i, upload_id in enumerate(upload_ids):
                name = sheet_names[i] if i < len(sheet_names) else f"Sheet {i + 1}"
                try:
                    sheet_data = await self._fetch_sheet_data(upload_id, factory_id)
                    if sheet_data is not None and len(sheet_data) > 0:
                        all_sheet_data.append({
                            "uploadId": upload_id,
                            "sheetName": name,
                            "data": sheet_data
                        })
                    else:
                        fetch_errors.append({"sheetName": name, "error": "无数据"})
                except Exception as e:
                    fetch_errors.append({"sheetName": name, "error": str(e)})
                    logger.error(f"Failed to process upload {upload_id}: {e}")

            if not all_sheet_data:
                return {
                    "success": False,
                    "error": "无法获取任何 Sheet 数据",
                    "fetchErrors": fetch_errors
                }

            if not can_view_prices:
                all_sheet_data = _restricted_sheets(all_sheet_data)
                if not all_sheet_data:
                    return {"success": True, "kpiComparison": [], "charts": [],
                            "aiSummary": RESTRICTED_SUMMARY_EMPTY, "priceRestricted": True}

            # 2. Extract KPIs per sheet
            kpi_comparison = self._extract_kpis(all_sheet_data)
            if can_view_prices:
                for item in kpi_comparison:
                    raw = item["kpis"]
                    labels = [business_text(str(key)) for key in raw]
                    # Keep distinct columns when two aliases share a display name.
                    item["kpis"] = {
                        label if labels.count(label) == 1 else key: value
                        for label, (key, value) in zip(labels, raw.items())
                    }
            if not can_view_prices:
                kpi_comparison = [
                    {**item, "kpis": {key: value for key, value in item.get("kpis", {}).items()
                                      if OPERATING_MEASURE.fullmatch(str(key).strip())}}
                    for item in kpi_comparison
                ]

            # 3. Build comparison charts
            charts = self._build_comparison_charts(kpi_comparison, all_sheet_data)

            # BI-PRICE-R2 L3: the hidden tier uses its own quantity-only prompt version.
            prompt_version = "cross-sheet-summary-v4" if can_view_prices else "cross-sheet-summary-qty-v1"
            key = result_key(cache_scope, "cross-sheet-summary", (all_sheet_data, kpi_comparison),
                             prompt_version=prompt_version, model_version="insights-routing-v1")
            llm_fallback = False
            async with analysis_result(key) as cached:
                if cached.entry.hit:
                    ai_summary = cached.entry.value["summary"]
                else:
                    try:
                        ai_summary = await self._generate_ai_summary(
                            kpi_comparison, all_sheet_data, can_view_prices=can_view_prices)
                        if not can_view_prices and _carries_amount(ai_summary):
                            ai_summary = RESTRICTED_SUMMARY
                        elif self.settings.llm_api_key and ai_summary and ai_summary.strip():
                            await cached.store({"summary": ai_summary})
                    except Exception as e:
                        logger.error(f"LLM summary failed, using statistical fallback: {e}")
                        ai_summary, _ = sheet_facts(kpi_comparison, all_sheet_data, can_view_prices=can_view_prices)
                        if not can_view_prices and _carries_amount(ai_summary):
                            ai_summary = RESTRICTED_SUMMARY
                        llm_fallback = True

            result: Dict[str, Any] = {
                "success": True,
                "kpiComparison": kpi_comparison,
                "charts": charts,
                "aiSummary": ai_summary,
                **cached.response_fields,
            }
            if fetch_errors:
                result["fetchErrors"] = fetch_errors
            if llm_fallback:
                result["llmFallback"] = True
            return result

        except Exception as e:
            logger.error(f"Cross-sheet aggregation failed: {e}", exc_info=True)
            return {"success": False, "error": str(e)}

    async def _fetch_sheet_data(
        self,
        upload_id: int,
        factory_id: str
    ) -> Optional[List[Dict[str, Any]]]:
        """Fetch data for a single upload from PostgreSQL"""
        try:
            from database.connection import is_postgres_enabled, get_db_context
            from database.repository import DynamicDataRepository

            if not is_postgres_enabled():
                logger.warning("PostgreSQL not enabled, cannot fetch sheet data")
                return None

            with get_db_context() as db:
                repo = DynamicDataRepository(db)
                rows = repo.get_by_upload_id(factory_id, upload_id)
                return rows if rows else None

        except Exception as e:
            logger.error(f"Failed to fetch data for upload {upload_id}: {e}")
            return None

    def _extract_kpis(
        self,
        all_sheet_data: List[Dict[str, Any]]
    ) -> List[Dict[str, Any]]:
        """Extract key numeric KPIs from each sheet"""
        kpi_comparison = []

        # KPI keywords by priority
        kpi_keywords = [
            ("营业收入", "revenue"),
            ("净利润", "net_profit"),
            ("毛利", "gross_profit"),
            ("毛利率", "gross_margin"),
            ("成本", "cost"),
            ("费用", "expense"),
            ("合计", "total"),
            ("收入", "income"),
            ("利润", "profit"),
        ]

        for sheet_info in all_sheet_data:
            df = pd.DataFrame(sheet_info["data"])
            if df.empty:
                continue

            kpis: Dict[str, float] = {}

            # Try to find KPI rows by first column label matching
            first_col = df.columns[0] if len(df.columns) > 0 else None
            numeric_cols = df.select_dtypes(include=[np.number]).columns.tolist()

            if first_col and first_col not in numeric_cols:
                # Financial report style: first column is labels, others are values
                for _, row in df.iterrows():
                    label = str(row.get(first_col, "")).strip()
                    if not label or is_rate(label):
                        continue

                    for keyword, _ in kpi_keywords:
                        if keyword in label:
                            # Sum all numeric values for this row
                            row_sum = 0
                            for nc in numeric_cols:
                                val = row.get(nc)
                                if pd.notna(val) and isinstance(val, (int, float)):
                                    row_sum += val
                            if row_sum != 0:
                                kpis[label] = round(row_sum, 2)
                            break

            # Fallback: use column sums for numeric columns
            if not kpis and numeric_cols:
                for col in [k for k in numeric_cols if not is_rate(k)][:6]:
                    col_sum = df[col].sum()
                    if pd.notna(col_sum) and col_sum != 0:
                        kpis[col] = round(float(col_sum), 2)

            kpi_comparison.append({
                "sheetName": sheet_info["sheetName"],
                "kpis": kpis
            })

        return kpi_comparison

    @staticmethod
    def _infer_dim_label_from_sheet_names(sheet_names: List[str]) -> Optional[str]:
        """
        A5 (Apr 20 2026): Guess whether sheet names represent a business
        dimension (门店/品牌/渠道/区域), so charts can say "各门店核心指标对比"
        instead of the generic "各报表核心指标对比".

        Returns the dim label (e.g. '门店') or None to fall back.
        """
        if not sheet_names:
            return None
        joined = " ".join(sheet_names)
        # Order matters: check the more specific first
        if any(kw in joined for kw in ("分店", "门店", "店铺", "店", "馆", "铺")):
            return "门店"
        if any(kw in joined for kw in ("品牌",)):
            return "品牌"
        if any(kw in joined for kw in ("渠道", "平台")):
            return "渠道"
        if any(kw in joined for kw in ("区域", "大区", "城市", "省")):
            return "区域"
        # Pure literal sheet labels (like "表E", "Sheet1") → fall back
        return None

    def _build_comparison_charts(
        self,
        kpi_comparison: List[Dict[str, Any]],
        all_sheet_data: List[Dict[str, Any]]
    ) -> List[Dict[str, Any]]:
        """Build ECharts configurations for cross-sheet comparison"""
        charts = []

        if not kpi_comparison:
            return charts

        # Collect all KPI keys across sheets
        all_kpi_keys: Dict[str, int] = {}
        for item in kpi_comparison:
            for key in item.get("kpis", {}):
                all_kpi_keys[key] = all_kpi_keys.get(key, 0) + 1

        # Find common KPIs (present in >= 2 sheets)
        common_keys = [k for k, count in all_kpi_keys.items() if count >= 2]
        if not common_keys:
            common_keys = list(all_kpi_keys.keys())[:5]

        sheet_names = [item["sheetName"] for item in kpi_comparison]
        # Truncate long names
        display_names = [n[:12] + "..." if len(n) > 15 else n for n in sheet_names]

        # A5 (Apr 20 2026): 动态标题 — 若 sheet 名看起来是业务维度值
        # (如门店/品牌/渠道), 标题换成 "各{维度} 核心指标对比" 而非僵化的 "各报表".
        dim_label = self._infer_dim_label_from_sheet_names(sheet_names)
        chart_title = f"各{dim_label}核心指标对比" if dim_label else "各报表核心指标对比"

        # Chart 1: Bar chart comparing top KPIs across sheets
        if common_keys:
            top_keys = common_keys[:4]
            series = []
            for key in top_keys:
                data_values = []
                for item in kpi_comparison:
                    val = item.get("kpis", {}).get(key, 0)
                    data_values.append(round(float(val), 2) if val else 0)
                series.append({
                    "name": key,
                    "type": "bar",
                    "data": data_values,
                    "emphasis": {"focus": "series"}
                })

            charts.append({
                "chartType": "bar",
                "title": chart_title,
                "config": {
                    "tooltip": {"trigger": "axis", "axisPointer": {"type": "shadow"}},
                    "legend": {"data": top_keys, "top": 30},
                    "grid": {"left": "3%", "right": "4%", "bottom": "3%", "top": 70, "containLabel": True},
                    "xAxis": {"type": "category", "data": display_names, "axisLabel": {"rotate": 20}},
                    "yAxis": {"type": "value"},
                    "series": series
                }
            })

        # No pie or cumulative waterfall: sheets can be overlapping views
        # of the same transactions, not contributions to a common total.

        # Chart 4: Quadrant scatter (Revenue x Margin) if both metrics found
        if len(kpi_comparison) >= 2:
            revenue_vals = []
            margin_vals = []
            scatter_names = []

            # Try to find revenue and profit for each sheet to compute margin
            for item in kpi_comparison:
                kpis = item.get("kpis", {})
                rev = None
                profit = None
                for k, v in kpis.items():
                    if "收入" in k and rev is None:
                        rev = float(v)
                    if "净利润" in k or "利润" in k:
                        profit = float(v)
                if rev and profit and abs(rev) > 0:
                    margin = profit / abs(rev) * 100
                    revenue_vals.append(rev)
                    margin_vals.append(round(margin, 1))
                    scatter_names.append(item["sheetName"][:12])

            if len(revenue_vals) >= 2:
                scatter_data = [[revenue_vals[i], margin_vals[i]] for i in range(len(revenue_vals))]
                avg_rev = sum(revenue_vals) / len(revenue_vals)
                avg_margin = sum(margin_vals) / len(margin_vals)

                charts.append({
                    "chartType": "scatter",
                    "title": "收入-利润率四象限分析",
                    "config": {
                        "tooltip": {
                            "trigger": "item",
                            "formatter": "__FMT__quadrant_scatter_tooltip"
                        },
                        "grid": {"left": "3%", "right": "4%", "bottom": "3%", "top": 50, "containLabel": True},
                        "xAxis": {"type": "value", "name": "收入",
                                  "splitLine": {"lineStyle": {"type": "dashed"}}},
                        "yAxis": {"type": "value", "name": "利润率(%)",
                                  "splitLine": {"lineStyle": {"type": "dashed"}}},
                        "series": [{
                            "type": "scatter",
                            "symbolSize": 20,
                            "data": [[scatter_data[i][0], scatter_data[i][1], scatter_names[i]]
                                     for i in range(len(scatter_data))],
                            "label": {"show": True, "formatter": "__FMT__quadrant_scatter_label",
                                      "position": "top", "fontSize": 11},
                            "markLine": {
                                "silent": True,
                                "lineStyle": {"type": "dashed", "color": "#9ca3af"},
                                "data": [
                                    {"xAxis": round(avg_rev, 2), "label": {"formatter": "平均收入"}},
                                    {"yAxis": round(avg_margin, 1), "label": {"formatter": "平均利润率"}}
                                ]
                            }
                        }]
                    }
                })

        # Chart 5: Radar chart for multi-dimensional comparison (if enough common KPIs)
        if len(common_keys) >= 3:
            radar_keys = common_keys[:6]

            # Normalize values to 0-100 for radar
            max_values = {}
            for key in radar_keys:
                vals = [abs(float(item.get("kpis", {}).get(key, 0) or 0)) for item in kpi_comparison]
                max_values[key] = max(vals) if vals else 1

            indicator = [
                {"name": k[:8], "max": round(max_values[k] * 1.2, 2) if max_values[k] > 0 else 100}
                for k in radar_keys
            ]

            radar_series_data = []
            for item in kpi_comparison:
                values = [
                    round(abs(float(item.get("kpis", {}).get(k, 0) or 0)), 2)
                    for k in radar_keys
                ]
                radar_series_data.append({
                    "name": item["sheetName"][:12],
                    "value": values
                })

            # Only show top 5 sheets in radar
            radar_series_data = radar_series_data[:5]

            charts.append({
                "chartType": "radar",
                "title": "多维度综合对比",
                "config": {
                    "tooltip": {"trigger": "item"},
                    "legend": {
                        "data": [d["name"] for d in radar_series_data],
                        "top": 30
                    },
                    "radar": {
                        "indicator": indicator,
                        "center": ["50%", "55%"],
                        "radius": "60%"
                    },
                    "series": [{
                        "type": "radar",
                        "data": radar_series_data,
                        "areaStyle": {"opacity": 0.15}
                    }]
                }
            })

        return charts

    async def _generate_ai_summary(
        self,
        kpi_comparison: List[Dict[str, Any]],
        all_sheet_data: List[Dict[str, Any]],
        *,
        can_view_prices: bool = False,
    ) -> Optional[str]:
        """Generate AI-powered cross-sheet summary using LLM.

        Without price permission the model gets a quantity-only prompt (BI-PRICE-R2 L3):
        it is never asked for revenue, profit, cost or amount figures.
        """
        facts, products = sheet_facts(kpi_comparison, all_sheet_data, can_view_prices=can_view_prices)
        if not self.settings.llm_api_key:
            return facts

        from common.llm_redactor import register_values_for_egress, restore_in_scope
        register_values_for_egress({
            "分部": [str(it["sheetName"]) for it in kpi_comparison if it.get("sheetName")],
            "产品": products,
        })

        try:
            if can_view_prices:
                # Facts are rendered separately. Keep each explanation independently
                # checkable so an unsupported claim cannot discard adjacent advice.
                system_text = (
                    "你是食品企业财务分析师。系统已经展示统计结论，你只写定性解读。"
                    "禁止输出数字、年份、百分比、金额、排名或高低比较，不复述报表。"
                    "用中文短句，不要标题、编号、寒暄、自问自答、Markdown 或字段代码。"
                )
                prompt = (
                    "各表可能重叠，禁止相加、排名或推算贡献。以下数据只供理解，不要引用数值。"
                    "亏损金额、影响金额未提供时不可估算。"
                    "选一个值得核查的经营现象，用“可能”说明原因，避免把推测当成事实。"
                    "再用“建议”说明具体核对哪些明细。原因和建议分别成句，每句单独一行，以句号结尾。\n" + facts
                )
            else:
                overview = "\n".join(
                    f"{it['sheetName']}：" + "，".join(f"{k}: {v:,.2f}" for k, v in it["kpis"].items())
                    for it in kpi_comparison
                )
                prompt = _quantity_only_prompt(overview)
                system_text = QUANTITY_SYSTEM_PROMPT

            # 经免费链 call_chain — 免费 fallback + 熔断保护。INSIGHTS slot 按
            # provider 注入免费 model, 此处去掉显式 model 字段。
            from common.llm_router import call_chain, SLOT, text_analysis_timeout
            from common.llm_metrics import llm_caller_context

            payload = {
                "messages": [
                    {
                        "role": "system",
                        "content": with_process_secret_harness(system_text)
                    },
                    {
                        "role": "user",
                        "content": prompt
                    }
                ],
                "temperature": 0.5,
                "max_tokens": 2000,
                "enable_thinking": False
            }

            async with llm_rate_limit():
                with llm_caller_context("cross_sheet_ai_summary"):
                    result = await call_chain(
                        SLOT.INSIGHTS, payload, timeout=text_analysis_timeout(60.0),
                    )
            raw = restore_in_scope(result["choices"][0]["message"]["content"])
            if not can_view_prices:
                return raw
            explanation = commentary(raw, facts)
            if not explanation:
                return facts
            if products or any("收入" in k or k == "销售额"
                               for item in kpi_comparison for k in item["kpis"]):
                return facts + "\n\n" + explanation
            return explanation

        except Exception as e:
            logger.error(f"LLM cross-sheet summary failed: {e}")
            raise

    async def close(self):
        """No-op: shared client lifecycle managed by main.py lifespan"""

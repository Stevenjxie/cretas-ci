"""What-If Pricing Simulator Service.

Calculates revenue, gross profit, and breakeven impacts when price, cost,
or traffic parameters are adjusted.  Uses a simplified linear price-elasticity
model tuned for restaurant / food-processing businesses.
"""
from __future__ import annotations

import logging
import re
from dataclasses import dataclass, field
from typing import Dict, List, Optional, Any

import pandas as pd

logger = logging.getLogger(__name__)

# ---------------------------------------------------------------------------
# Restaurant price-elasticity coefficient (simplified linear model)
# A 1% price increase leads to ~1.2% traffic decrease for mid-range restaurants.
# ---------------------------------------------------------------------------
DEFAULT_ELASTICITY = -1.2


class MissingRevenueError(ValueError):
    """The upload has no usable revenue figure, so nothing can be simulated."""


class MissingCostError(ValueError):
    """The upload has no cost figure, so profit cannot be simulated (B676-R2)."""


# Columns whose name says money goes out never count as revenue (B676-R2): a generic
# 金额/合计 column such as 采购金额 or 成本合计 used to be summed as income.
_COST_WORDS = ('成本', '采购', '费用', '支出', '工资', '租金', '房租', '进货',
               'cost', 'cogs', 'purchase', 'expense', 'wage', 'rent')


@dataclass
class ScenarioInput:
    """A single scenario to simulate."""
    name: str = "baseline"
    priceChangePct: float = 0.0       # e.g. 10 means +10%
    costChangePct: float = 0.0
    trafficChangePct: float = 0.0


@dataclass
class ScenarioResult:
    """Simulation output for one scenario."""
    name: str
    priceChangePct: float
    costChangePct: float
    trafficChangePct: float
    # Current (baseline) metrics
    currentRevenue: float = 0.0
    currentCost: float = 0.0
    currentGrossProfit: float = 0.0
    currentGrossMargin: float = 0.0
    # Projected metrics
    projectedRevenue: float = 0.0
    projectedCost: float = 0.0
    projectedGrossProfit: float = 0.0
    projectedGrossMargin: float = 0.0
    # Impact deltas
    revenueImpact: float = 0.0
    revenueImpactPct: float = 0.0
    grossProfitImpact: float = 0.0
    grossProfitImpactPct: float = 0.0
    # Breakeven
    breakevenPriceChangePct: Optional[float] = None


@dataclass
class SensitivityCell:
    """One cell in the sensitivity matrix."""
    priceChangePct: float
    costChangePct: float
    grossProfit: float
    grossMargin: float


@dataclass
class CostStructure:
    """Extracted cost structure from uploaded data."""
    totalRevenue: float = 0.0
    totalCost: float = 0.0
    # B676-R2: a ratio exists only when its own column is in the upload; there are
    # no industry defaults any more (they used to be returned as if uploaded).
    ingredientRatio: Optional[float] = None
    laborRatio: Optional[float] = None
    rentRatio: Optional[float] = None
    grossMargin: float = 0.0
    revenueColumn: str = ''
    costColumns: List[str] = field(default_factory=list)


class WhatIfSimulator:
    """Core calculation engine for What-If simulations."""

    def __init__(self, elasticity: Optional[float] = None):
        # B676-R3 (review P2-f): the default elasticity is an assumption, not upload
        # data; the result says so whenever it was used.
        self.elasticity_assumed = elasticity is None
        self.elasticity = DEFAULT_ELASTICITY if elasticity is None else elasticity

    # ------------------------------------------------------------------
    # Public API
    # ------------------------------------------------------------------

    def simulate(
        self,
        data: pd.DataFrame,
        scenarios: List[ScenarioInput],
    ) -> Dict[str, Any]:
        """Run simulation for one or more scenarios against the uploaded data.

        Returns a dict with:
          - costStructure: extracted cost breakdown
          - scenarios: list of ScenarioResult dicts
          - sensitivityMatrix: 2-D grid of price x cost combinations
        """
        cost_structure = self._extract_cost_structure(data)

        results: List[Dict[str, Any]] = []
        for sc in scenarios:
            result = self._run_scenario(cost_structure, sc)
            results.append(self._scenario_result_to_dict(result))

        # Build sensitivity matrix (price -30..+30 step 10, cost -20..+20 step 10)
        sensitivity = self._build_sensitivity_matrix(cost_structure)

        # Multi-scenario comparison chart data (optimistic / baseline / pessimistic)
        comparison_chart = self._build_comparison_chart(cost_structure)

        return {
            "costStructure": {
                "totalRevenue": round(cost_structure.totalRevenue, 2),
                "totalCost": round(cost_structure.totalCost, 2),
                "ingredientRatio": self._ratio(cost_structure.ingredientRatio),
                "laborRatio": self._ratio(cost_structure.laborRatio),
                "rentRatio": self._ratio(cost_structure.rentRatio),
                "grossMargin": round(cost_structure.grossMargin, 4),
                "revenueColumn": cost_structure.revenueColumn,
                "costColumns": list(cost_structure.costColumns),
            },
            "scenarios": results,
            "sensitivityMatrix": sensitivity,
            "comparisonChart": comparison_chart,
            "assumptions": [self._elasticity_assumption()],
        }

    # ------------------------------------------------------------------
    # Cost structure extraction
    # ------------------------------------------------------------------

    def _extract_cost_structure(self, df: pd.DataFrame) -> CostStructure:
        """Extract revenue and cost from named upload columns only.

        B676 (2026-12-11): no revenue -> MissingRevenueError (was a synthetic 1,000,000).
        B676-R2: no cost column -> MissingCostError (cost was 75% of revenue from
        default ratios); generic 金额/合计 columns that name a cost are never revenue;
        the columns actually used are returned so the caller can see the basis.
        """
        cs = CostStructure()
        cols_lower = {c: self._header_text(c) for c in df.columns}

        revenue_col = self._find_column(cols_lower, [
            '营业收入', '收入', '销售额', '销售收入', 'revenue', 'sales',
            '总收入', '营收',
        ], exclude=_COST_WORDS)
        if not revenue_col:
            revenue_col = self._find_column(cols_lower, ['金额', 'amount', '合计'], exclude=_COST_WORDS)
        if not revenue_col:
            raise MissingRevenueError(
                "上传表中未找到收入列（如营业收入、销售额），无法进行价格模拟")
        cs.revenueColumn = str(revenue_col)
        cs.totalRevenue = self._column_total(df, revenue_col)
        if not cs.totalRevenue > 0:
            raise MissingRevenueError(
                f"收入列「{revenue_col}」合计不大于 0，无法进行价格模拟，请检查上传表的收入数据")

        parts = {
            'ingredientRatio': self._find_column(cols_lower, ['原料成本', '食材成本', '原材料', 'ingredient', '食材']),
            'laborRatio': self._find_column(cols_lower, ['人工成本', '人力成本', '工资', 'labor', '人工']),
            'rentRatio': self._find_column(cols_lower, ['租金', '房租', 'rent', '租赁']),
        }
        part_totals = {}
        for name, column in parts.items():
            if column and column != revenue_col:
                part_totals[name] = (column, self._column_total(df, column))
                setattr(cs, name, part_totals[name][1] / cs.totalRevenue)
        # A total-cost column is searched among the other columns, so 原料成本 is
        # never mistaken for the whole cost.
        component_columns = {column for column, _ in part_totals.values()}
        cost_col = self._find_column({c: low for c, low in cols_lower.items()
                                      if c not in component_columns and c != revenue_col}, [
            '营业成本', '总成本', '销售成本', '直接成本', '成本', 'cost', 'cogs',
        ])
        if cost_col:
            cs.totalCost = self._column_total(df, cost_col)
            cs.costColumns = [str(cost_col)]
        elif part_totals:
            # Only the components the upload has; nothing is added for missing ones.
            cs.totalCost = sum(total for _, total in part_totals.values())
            cs.costColumns = [str(column) for column, _ in part_totals.values()]
        else:
            raise MissingCostError(
                "上传表中未找到成本列（如营业成本、原料成本、人工成本），无法模拟利润")
        cs.grossMargin = (cs.totalRevenue - cs.totalCost) / cs.totalRevenue

        # Clamp gross margin to reasonable range
        cs.grossMargin = max(-1.0, min(1.0, cs.grossMargin))

        return cs

    # ------------------------------------------------------------------
    # Scenario calculation
    # ------------------------------------------------------------------

    def _run_scenario(self, cs: CostStructure, sc: ScenarioInput) -> ScenarioResult:
        """Compute projected metrics for a single scenario."""
        price_mult = 1 + sc.priceChangePct / 100
        cost_mult = 1 + sc.costChangePct / 100

        # Traffic change = explicit change + elasticity-driven change from price
        elasticity_traffic_change = self.elasticity * sc.priceChangePct  # pct
        total_traffic_change_pct = sc.trafficChangePct + elasticity_traffic_change
        traffic_mult = 1 + total_traffic_change_pct / 100

        projected_revenue = cs.totalRevenue * price_mult * traffic_mult
        projected_cost = cs.totalCost * cost_mult * traffic_mult  # costs scale with traffic
        projected_gp = projected_revenue - projected_cost
        projected_gm = projected_gp / projected_revenue if projected_revenue != 0 else 0

        current_gp = cs.totalRevenue - cs.totalCost

        # Breakeven: find price change % where projected GP = current GP
        # GP(p) = Rev * (1+p/100) * traffic(p) - Cost * costMult * traffic(p)
        # Setting GP(p) = current_gp and solving is complex with elasticity;
        # use simple iterative search.
        breakeven_pct = self._find_breakeven(cs, sc)

        return ScenarioResult(
            name=sc.name,
            priceChangePct=sc.priceChangePct,
            costChangePct=sc.costChangePct,
            trafficChangePct=sc.trafficChangePct,
            currentRevenue=round(cs.totalRevenue, 2),
            currentCost=round(cs.totalCost, 2),
            currentGrossProfit=round(current_gp, 2),
            currentGrossMargin=round(cs.grossMargin, 4),
            projectedRevenue=round(projected_revenue, 2),
            projectedCost=round(projected_cost, 2),
            projectedGrossProfit=round(projected_gp, 2),
            projectedGrossMargin=round(projected_gm, 4),
            revenueImpact=round(projected_revenue - cs.totalRevenue, 2),
            revenueImpactPct=round((projected_revenue / cs.totalRevenue - 1) * 100, 2) if cs.totalRevenue else 0,
            grossProfitImpact=round(projected_gp - current_gp, 2),
            grossProfitImpactPct=round((projected_gp / current_gp - 1) * 100, 2) if current_gp else 0,
            breakevenPriceChangePct=breakeven_pct,
        )

    def _find_breakeven(self, cs: CostStructure, sc: ScenarioInput) -> Optional[float]:
        """Find the price change % that keeps gross profit equal to current level.

        Uses binary search over [-50, +50] range.
        """
        current_gp = cs.totalRevenue - cs.totalCost
        if current_gp <= 0:
            return None

        cost_mult = 1 + sc.costChangePct / 100

        def gp_at_price(p_pct: float) -> float:
            price_m = 1 + p_pct / 100
            traffic_change = sc.trafficChangePct + self.elasticity * p_pct
            traffic_m = 1 + traffic_change / 100
            rev = cs.totalRevenue * price_m * traffic_m
            cost = cs.totalCost * cost_mult * traffic_m
            return rev - cost

        # Binary search
        lo, hi = -50.0, 50.0
        for _ in range(50):
            mid = (lo + hi) / 2
            if gp_at_price(mid) < current_gp:
                lo = mid
            else:
                hi = mid

        result = round((lo + hi) / 2, 2)
        # Only return if the breakeven point is within a reasonable range
        if -50 <= result <= 50:
            return result
        return None

    # ------------------------------------------------------------------
    # Sensitivity matrix
    # ------------------------------------------------------------------

    def _build_sensitivity_matrix(self, cs: CostStructure) -> List[Dict[str, Any]]:
        """Build a 2-D sensitivity grid: price changes vs cost changes."""
        price_steps = list(range(-30, 31, 10))   # -30, -20, -10, 0, 10, 20, 30
        cost_steps = list(range(-20, 21, 10))     # -20, -10, 0, 10, 20

        cells: List[Dict[str, Any]] = []
        for p in price_steps:
            for c in cost_steps:
                price_m = 1 + p / 100
                cost_m = 1 + c / 100
                traffic_change = self.elasticity * p
                traffic_m = 1 + traffic_change / 100

                rev = cs.totalRevenue * price_m * traffic_m
                cost_val = cs.totalCost * cost_m * traffic_m
                gp = rev - cost_val
                gm = gp / rev if rev != 0 else 0

                cells.append({
                    "priceChangePct": p,
                    "costChangePct": c,
                    "grossProfit": round(gp, 2),
                    "grossMargin": round(gm, 4),
                })

        return cells

    # ------------------------------------------------------------------
    # Comparison chart (optimistic / baseline / pessimistic)
    # ------------------------------------------------------------------

    def _build_comparison_chart(self, cs: CostStructure) -> Dict[str, Any]:
        """Pre-built 3-scenario comparison for the frontend chart."""
        presets = [
            ScenarioInput(name="pessimistic", priceChangePct=-10, costChangePct=10, trafficChangePct=-15),
            ScenarioInput(name="baseline", priceChangePct=0, costChangePct=0, trafficChangePct=0),
            ScenarioInput(name="optimistic", priceChangePct=5, costChangePct=-5, trafficChangePct=10),
        ]
        labels = ["悲观", "基准", "乐观"]
        revenues = []
        costs = []
        profits = []

        for sc in presets:
            r = self._run_scenario(cs, sc)
            revenues.append(round(r.projectedRevenue, 2))
            costs.append(round(r.projectedCost, 2))
            profits.append(round(r.projectedGrossProfit, 2))

        return {
            "labels": labels,
            "revenues": revenues,
            "costs": costs,
            "profits": profits,
        }

    # ------------------------------------------------------------------
    # Helpers
    # ------------------------------------------------------------------

    @staticmethod
    def _column_total(df: pd.DataFrame, column: str) -> float:
        """Sum a column as a plain Python float.

        A whole-number column sums to ``numpy.int64``, ``round()`` keeps that type and
        the response model cannot serialize it: the route answered HTTP 500 for an
        upload whose amounts were all integers (B653, ACC-C-1211-r2 upload 5364).
        """
        return float(pd.to_numeric(df[column], errors='coerce').sum())

    def _elasticity_assumption(self) -> Dict[str, Any]:
        if self.elasticity_assumed:
            text = (f"价格弹性系数 {self.elasticity} 是系统默认假设（价格每上调 1%，客流约下降 "
                    f"{abs(self.elasticity)}%），不是从上传数据算出的；预测收入、敏感性矩阵和保本点都依赖它，"
                    "可在请求中指定 elasticity。")
        else:
            text = f"价格弹性系数 {self.elasticity} 由请求指定，不是从上传数据算出的。"
        return {"field": "elasticity", "value": self.elasticity, "assumed": True,
                "source": "default" if self.elasticity_assumed else "request", "text": text}

    @staticmethod
    def _header_text(column: Any) -> str:
        """Lowercased header with camelCase split (CurrentSales -> current sales)."""
        return re.sub(r"([a-z])([A-Z])", r"\1 \2", str(column)).lower()

    @staticmethod
    def _contains(header: str, word: str) -> bool:
        """Chinese words match as substrings; English words only as whole words
        (B676-R3, review P2-h: 'rent' must not hit 'current' / 'parent')."""
        if word.isascii():
            return re.search(rf"(?<![a-z]){re.escape(word)}(?![a-z])", header) is not None
        return word in header

    @staticmethod
    def _ratio(value: Optional[float]) -> Optional[float]:
        return None if value is None else round(value, 4)

    @staticmethod
    def _find_column(cols_lower: Dict[str, str], keywords: List[str],
                     exclude: tuple = ()) -> Optional[str]:
        """First column whose lowercased name contains a keyword.

        Only header-contains-keyword counts (B676-R2: the old reverse test made a
        column named "a" match "sales"); headers containing an ``exclude`` word skip.
        """
        for kw in keywords:
            kw_lower = kw.lower()
            for orig, low in cols_lower.items():
                if (WhatIfSimulator._contains(low, kw_lower)
                        and not any(WhatIfSimulator._contains(low, word) for word in exclude)):
                    return orig
        return None

    @staticmethod
    def _scenario_result_to_dict(r: ScenarioResult) -> Dict[str, Any]:
        return {
            "name": r.name,
            "priceChangePct": r.priceChangePct,
            "costChangePct": r.costChangePct,
            "trafficChangePct": r.trafficChangePct,
            "currentRevenue": r.currentRevenue,
            "currentCost": r.currentCost,
            "currentGrossProfit": r.currentGrossProfit,
            "currentGrossMargin": r.currentGrossMargin,
            "projectedRevenue": r.projectedRevenue,
            "projectedCost": r.projectedCost,
            "projectedGrossProfit": r.projectedGrossProfit,
            "projectedGrossMargin": r.projectedGrossMargin,
            "revenueImpact": r.revenueImpact,
            "revenueImpactPct": r.revenueImpactPct,
            "grossProfitImpact": r.grossProfitImpact,
            "grossProfitImpactPct": r.grossProfitImpactPct,
            "breakevenPriceChangePct": r.breakevenPriceChangePct,
        }

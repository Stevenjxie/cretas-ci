"""Compute factory facts once; renderers and findings consume the same points."""
from dataclasses import dataclass
from decimal import Decimal, InvalidOperation
import math
import re
from typing import Optional

import pandas as pd
from smartbi.services.financial import metrics as M


def number(value) -> Optional[float]:
    try:
        v = float(value)
        return v if math.isfinite(v) else None
    except (TypeError, ValueError):
        return None


def complete_manufacturing_cost(row) -> bool:
    """Require actual, finite, reconciled cost components; never infer zeros."""
    amounts = []
    for column in ('材料成本', '人工成本', '设备成本', '其他成本', '总成本'):
        value = row.get(column)
        if value is None or isinstance(value, bool):
            return False
        try:
            amount = Decimal(str(value))
        except (InvalidOperation, TypeError, ValueError):
            return False
        if not amount.is_finite() or amount < 0:
            return False
        amounts.append(amount)
    return sum(amounts[:4], Decimal('0')) == amounts[4]


def display(value: Decimal | float, *, places: int = 2) -> str:
    return f'{value:,.{places}f}'.rstrip('0').rstrip('.')


HIGHER_IS_BETTER = ('production.quality', 'quality.pass', 'production.yield', 'production.oee')
LOWER_IS_BETTER = ('cost.unit', 'quality.defect', 'quality.counts', 'process.loss')


@dataclass
class Series:
    key: str
    title: str
    domain: str
    unit: str
    points: list[tuple[str, float]]
    source: str
    aggregate: str = 'sum'
    numerator: Optional[float] = None
    denominator: Optional[float] = None
    quantity_places: int = 2
    quantity_total: Decimal | None = None
    metric_name: str | None = None

    def display(self, value: Decimal | float) -> str:
        return display(value, places=self.quantity_places)

    @property
    def total(self):
        if self.quantity_total is not None:
            return self.quantity_total
        if self.aggregate in ('flow', 'nonadditive'):
            return None
        if self.aggregate == 'cohort':
            return self.points[0][1] if self.points else None
        if self.aggregate == 'balance':
            return self.points[-1][1] if self.points else None
        if self.aggregate == 'ratio':
            return M.ratio(self.numerator, self.denominator).value
        if self.aggregate == 'unit_cost':
            return M.ratio(self.numerator, self.denominator, 1).value
        return M.total(v for _, v in self.points)

    @property
    def cumulative(self):
        total = M.total(v for _, v in self.points)
        running = 0.0
        result = []
        for _, value in self.points:
            running += value
            r = M.ratio(running, total).value
            result.append(None if r is None else round(r, 1))
        return result

    def findings(self, *, include_summary=True):
        out = {'good': [], 'attention': [], 'suggestions': []}
        if not self.points:
            return out
        metric = self.metric_name or self.title
        if all(value == 0 for _, value in self.points):
            count_unit = '天' if all(re.fullmatch(r'\d{4}-\d{2}-\d{2}', label) for label, _ in self.points) else '个点'
            out['attention'].append(f'{metric}全部为 0（共 {len(self.points)} {count_unit}）')
            return out
        high = max(self.points, key=lambda p: p[1])
        low = min(self.points, key=lambda p: p[1])
        if include_summary and self.total is not None:
            # A recorded total is neutral: larger cost, defects or expiry is not success.
            if self.aggregate == 'balance':
                out['attention'].append(f'{metric}期末 {self.display(self.total)}{self.unit}')
            elif self.aggregate == 'sum':
                out['attention'].append(f'{metric}合计 {self.display(self.total)}{self.unit}')
            else:
                out['attention'].append(f'整体{metric} {self.display(self.total)}{self.unit}')
        out['attention'].append(f'最高为{high[0]} {self.display(high[1])}{self.unit}；最低为{low[0]} {self.display(low[1])}{self.unit}')
        action = ('核查不良记录、检验数量和对应批次' if self.domain == '质量' else
                  '核查成本归集、对应产量和计价单位' if self.domain == '成本' else
                  '核对批次余额、到期日并安排库存处理' if self.domain == '库存' else
                  '对照确认收货明细复核供应商、数量和价格单位' if self.domain == '采购' else
                  '核对订单状态、退货与保存金额' if self.domain == '销售' else
                  '核对批次、报工记录和实际单位')
        # Point the owner at the problem end of the range; the best day is not a problem.
        if self.key.startswith(HIGHER_IS_BETTER):
            out['suggestions'].append(f'{action}；先回查最低的{low[0]}（{self.display(low[1])}{self.unit}）')
        elif self.key.startswith(LOWER_IS_BETTER):
            out['suggestions'].append(f'{action}；先回查最高的{high[0]}（{self.display(high[1])}{self.unit}）')
        else:
            out['suggestions'].append(action)
        return out


def grouped(frame: pd.DataFrame, dimension: str, value: str, *, ratio_denominator: str = '', bounded=True):
    """Missing/non-finite operands invalidate a metric, not turn into zero."""
    columns = [dimension, value] + ([ratio_denominator] if ratio_denominator else [])
    if frame.empty or any(c not in frame for c in columns):
        return None
    if frame[dimension].isna().any():
        return None
    work = frame[columns].copy()
    for col in columns[1:]:
        work[col] = work[col].map(number)
        if work[col].isna().any():
            return None
    groups = work.groupby(dimension, sort=True, dropna=False)[columns[1:]].sum()
    points = []
    for key, row in groups.iterrows():
        if ratio_denominator:
            if row[ratio_denominator] <= 0 or row[value] < 0 or (bounded and row[value] > row[ratio_denominator]):
                return None
            val = M.ratio(row[value], row[ratio_denominator]).value
        else:
            val = float(row[value])
        points.append((str(key), val))
    return sorted(points, key=lambda p: [int(s) if s.isdigit() else s for s in re.split(r'(\d+)', p[0])])

"""Sheet-local direction facts and pre-delivery checks for structured insights."""
import json
import math
import re

import pandas as pd

from ..domain_standard_fields import STANDARD_FIELDS
from .data_summarizer import period_column

_NAMES = {key: [key, *spec["synonyms"]] for key, spec in STANDARD_FIELDS.items()}
_NAMES["revenue"].extend(["营收", "营业额", "sales_revenue"])
_NAMES["net_profit"].append("profit")
_NAMES["loss"] = ["loss", "亏损"]
_KEYS = {name.lower(): key for key, names in _NAMES.items() for name in names}
_UP = "上升 增长 增加 提高 提升 上涨 升至 增至 涨到 升到 走高 攀升 反弹 回升 上行 翻倍".split()
_DOWN = "下降 减少 降低 下滑 下跌 降至 回落 降到 走低 下行 缩水 萎缩 腰斩".split()
_MAGNITUDE = {"收窄": "下降", "扩大": "上升"}
_SENTIMENT = {"改善": 1, "走强": 1, "恶化": -1, "走弱": -1}
# Unknown metrics have no assumed business preference.
_POLARITY = {
    "revenue": 1, "gross_profit": 1, "net_profit": 1,
    "gross_margin_rate": 1, "net_margin_rate": 1, "output_quantity": 1, "客流": 1,
    "cost": -1, "expense": -1, "期间费用": -1, "loss": -1,
}
_WORD = re.compile("|".join([*_UP, *_DOWN, *_MAGNITUDE, *_SENTIMENT]) + r"|持平|[增减升降](?=\s*\d)")
_LATEST = re.compile(r"环比|较上[期月周季日]|最新一期|最后一期")
_CONTINUATION = re.compile(r"\s*(?:呈现|呈|整体|总体|明显|持续|环比|较上期|小幅|大幅)*" + r"(?:" + _WORD.pattern + ")")


def _direction(start, end):
    if not (math.isfinite(start) and math.isfinite(end)):
        return None
    if math.isclose(start, end, rel_tol=1e-12):
        return "持平"
    return "上升" if end > start else "下降"


def _series(df):
    from smartbi.services.row_level_qa import identifier_columns
    from .sheet_facts import is_rate

    ids = identifier_columns(list(df.columns), None, df)
    time, dates = period_column(df)
    if time is None:
        for name in df:
            if re.fullmatch(r"年份|年度|月份|季度|期间|year|month|quarter|time_period", name, re.I):
                time = name
                dates = pd.to_numeric(df[name].astype(str).str.rstrip("年月"), errors="coerce")
                if dates.count() < 2:
                    dates = None
                break
    if dates is not None:
        dates = dates.dropna().sort_values()
        df = df.loc[dates.index]
    values = {}
    for name in df:
        if name == time or name in ids or pd.api.types.is_bool_dtype(df[name]):
            continue
        series = df[name]
        if not pd.api.types.is_numeric_dtype(series):
            raw = series.astype(str).str.strip().str.replace(",", "", regex=False)
            series = pd.to_numeric(raw.str.rstrip("%％"), errors="coerce")
            series = series.where(~raw.str.endswith(("%", "％")), series / 100)
        if series.count() < 2:
            continue
        series = series.astype(float)
        if dates is not None and not dates.is_unique:
            # Without weights use the period mean for explicit rates. Derived
            # margins below divide period totals, never sums of percentages.
            grouped = series.groupby(dates)
            series = grouped.mean() if is_rate(name) else grouped.sum(min_count=1)
        values[name] = series
    return values, dates


class Directions:
    def __init__(self, df):
        from .plain_analysis import field_key

        self.facts = {}
        self.magnitudes = {}
        self.keys = {}
        self.lines = []
        self.pattern = None
        if len(df) < 2:
            return
        values, dates = _series(df)
        columns = {}
        for name in values:
            label = re.sub(r"[(（][^()（）]*[)）]$", "", name).strip()
            key = _KEYS.get(field_key(label), label)
            columns.setdefault(key, []).append(name)

        # Rates are compared point by point. Never override an explicit column.
        if len(columns.get("revenue", [])) == 1:
            sales = values[columns["revenue"][0]]
            for profit, rate in [("net_profit", "net_margin_rate"), ("gross_profit", "gross_margin_rate")]:
                if rate not in columns and len(columns.get(profit, [])) == 1:
                    values[rate] = values[columns[profit][0]] / sales.where(sales != 0)
                    columns[rate] = [rate]

        for key, names in columns.items():
            for name in names:
                series = values[name]
                if len(series) < 2:
                    continue
                overall = _direction(series.iloc[0], series.iloc[-1])
                latest = _direction(series.iloc[-2], series.iloc[-1]) if dates is not None else None
                if not overall and not latest:
                    continue
                aliases = _NAMES.get(key, [key]) if len(names) == 1 else []
                label = aliases[1] if len(aliases) > 1 else name
                if name != label and name in df:
                    label = f"{name} / {label}"
                parts = ([f"首尾{overall}"] if overall else []) + ([f"环比{latest}"] if latest else [])
                self.lines.append(label + "：" + "，".join(parts))
                magnitude = (_direction(abs(series.iloc[0]), abs(series.iloc[-1])),
                             _direction(abs(series.iloc[-2]), abs(series.iloc[-1])) if dates is not None else None)
                for alias in [name, *aliases]:
                    if alias:
                        self.facts[alias.lower()] = (overall, latest)
                        self.magnitudes[alias.lower()] = magnitude
                        self.keys[alias.lower()] = key
                # A loss inferred from profit is meaningful only in loss-making periods.
                if key == "net_profit" and len(names) == 1 and "loss" not in columns:
                    loss = tuple(direction if series.iloc[start] <= 0 and series.iloc[-1] <= 0 else None
                                 for start, direction in zip((0, -2), magnitude))
                    if any(loss):
                        self.facts["亏损"] = self.magnitudes["亏损"] = loss
                        self.keys["亏损"] = "loss"
        if self.facts:
            self.pattern = re.compile("|".join(map(re.escape, sorted(self.facts, key=len, reverse=True))), re.I)

    def prompt(self):
        if not self.lines:
            return ""
        return "\n系统核定方向（首尾为全期，环比为末期对上期，率按各期比率比较，必须遵守）：\n" + "\n".join(self.lines)

    def contradicts(self, clause):
        if not self.pattern:
            return False
        # A denominator in a unit tag or formula is not the subject of the claim.
        clause = re.sub(r"\[按[^]]+\]|[（(][^()（）]*[/÷][^()（）]*[）)]", "", clause)
        matches = list(self.pattern.finditer(clause))
        for i, metric in enumerate(matches):
            end = matches[i+1].start() if i+1 < len(matches) else len(clause)
            tail = clause[metric.end():end]
            if tail.startswith(("率", "占比", "增速", "增长率", "增幅", "差额", "目标")):
                continue
            for word in _WORD.finditer(tail):
                before = tail[:word.start()]
                if before.endswith(("未", "没有", "并非", "不", "预计", "未见")):
                    continue
                if tail[word.end():].startswith(("率", "空间", "计划", "目标")):
                    continue
                alias = metric[0].lower()
                context = clause[metric.start() if i else 0:end]
                period = 1 if _LATEST.search(context) else 0
                actual = self.facts[alias][period]
                if word[0] in _MAGNITUDE:
                    actual = self.magnitudes[alias][period]
                    claim = _MAGNITUDE[word[0]]
                elif word[0] in _SENTIMENT:
                    key = self.keys[alias]
                    polarity = _POLARITY.get(key)
                    if polarity is None:
                        continue
                    if key == "loss":
                        actual = self.magnitudes[alias][period]
                    claim = "上升" if polarity * _SENTIMENT[word[0]] > 0 else "下降"
                else:
                    claim = "持平" if word[0] == "持平" else (
                        "上升" if word[0] in _UP or word[0] in ("增", "升") else "下降")
                if actual and actual != claim:
                    return True
        return False

    def clean(self, text):
        # Keep independent clauses in mixed summaries, including the final fragment.
        parts = re.split(r"(?<=[。！？；;，\n])|(?<=\.)(?=\s)", text)
        kept = []
        for part in parts:
            continuation = kept and kept[-1].endswith("，") and _CONTINUATION.match(part)
            if not self.contradicts(kept[-1] + part if continuation else part):
                kept.append(part)
            elif kept and kept[-1].endswith("，") and not part.endswith("，"):
                kept[-1] = kept[-1][:-1] + (part[-1] if part[-1] in "。！？；;\n" else "")
        return "".join(kept)

    def checked(self, value):
        if isinstance(value, dict):
            return {k: self.checked(v) for k, v in value.items()}
        if isinstance(value, list):
            items = [self.checked(v) for v in value]
            return [v for v in items if not (isinstance(v, dict) and v.get("text") == ""
                                             and v.get("type") != "_meta")]
        return self.clean(value) if isinstance(value, str) else value


class CheckedStream:
    """Hold one JSON string across chunks, decoding escapes before inspection."""
    def __init__(self, directions):
        self.directions = directions
        self.pending = ""
        self.quoted = False
        self.escaped = False

    def push(self, chunk):
        if not self.directions.pattern:
            return chunk
        out = []
        for char in chunk:
            if self.escaped:
                self.escaped = False
            elif self.quoted and char == "\\":
                self.escaped = True
            elif char == '"':
                if self.quoted:
                    raw = self.pending + char
                    try:
                        value = json.loads(raw)
                    except ValueError:
                        out.append(self.directions.clean(raw))
                    else:
                        out.append(json.dumps(self.directions.clean(value), ensure_ascii=False))
                    self.pending = ""
                    self.quoted = False
                    continue
                out.append(self.directions.clean(self.pending))
                self.pending = ""
                self.quoted = True
            self.pending += char
            if not self.quoted and char in "。！？；\n":
                out.append(self.directions.clean(self.pending))
                self.pending = ""
        return "".join(out)

    def flush(self):
        return "" if self.quoted else self.directions.clean(self.pending)

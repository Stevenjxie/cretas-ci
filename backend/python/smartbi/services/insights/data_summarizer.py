from __future__ import annotations
"""
Data preparation utilities: DataFrame-to-text summary, column humanization,
digest computation, and placeholder detection.

All functions are stateless (no LLM calls).
"""
import json
import logging
import re
from typing import List

import numpy as np
import pandas as pd

logger = logging.getLogger(__name__)


# ---------------------------------------------------------------------------
# Column humanization
# ---------------------------------------------------------------------------

def humanize_col(name: str) -> str:
    """Humanize a single column name for LLM prompts.

    Transforms:
      'Column_34' -> '指标34'
      '2025-01-01' -> '1月'
      '2025-01-01_预算数' -> '1月预算数'
      '2025-02-01_实际数' -> '2月实际数'
    """
    if not name or not isinstance(name, str):
        return str(name)
    # Column_N -> 指标N
    m = re.match(r'^Column_(\d+)$', name, re.IGNORECASE)
    if m:
        return f"指标{m.group(1)}"
    # YYYY-MM-DD_suffix -> M月suffix
    m = re.match(r'^(\d{4})-(\d{2})-\d{2}_(.+)$', name)
    if m:
        month = int(m.group(2))
        return f"{month}月{m.group(3)}"
    # Bare YYYY-MM-DD -> M月
    m = re.match(r'^(\d{4})-(\d{2})-\d{2}$', name)
    if m:
        month = int(m.group(2))
        return f"{month}月"
    return name


def humanize_df_columns(df: pd.DataFrame) -> pd.DataFrame:
    """Return a copy of *df* with humanized column names (for LLM prompts only)."""
    new_cols: dict[str, str] = {}
    seen: dict[str, int] = {}
    for c in df.columns:
        humanized = humanize_col(c)
        count = seen.get(humanized, 0)
        seen[humanized] = count + 1
        new_cols[c] = f"{humanized}_{count + 1}" if count else humanized
    return df.rename(columns=new_cols)


def is_placeholder_col(name: str) -> bool:
    """Check if a column name is an auto-generated placeholder (no business meaning)."""
    s = str(name)
    return bool(re.match(
        r'^(Column_\d+|指标\d+|数据列\d+|Unnamed|Unnamed:\s*\d+)$', s, re.IGNORECASE,
    ))


# ---------------------------------------------------------------------------
# Data summaries for LLM prompts
# ---------------------------------------------------------------------------

_DATE_VALUE = re.compile(
    r"(\d{4})[-/.](\d{1,2})(?:[-/.](\d{1,2}))?(?:[ T]\d{1,2}:\d{2}(?::\d{2})?)?|(\d{4})年(\d{1,2})月(?:(\d{1,2})[日号]?)?")


def _cell_date(value):
    """单元格的值 → 日期; 认不出回 NaT。不依赖 pandas 的格式推断 (线上与 CI 的 pandas 版本不同)。"""
    if value is None or value != value:
        return pd.NaT
    if hasattr(value, "year") and hasattr(value, "month"):
        try:
            return pd.Timestamp(value)
        except (ValueError, TypeError):
            return pd.NaT
    found = _DATE_VALUE.fullmatch(str(value).strip())
    if not found:
        return pd.NaT
    year, month, day = (found.group(1), found.group(2), found.group(3)) if found.group(1) else (
        found.group(4), found.group(5), found.group(6))
    try:
        return pd.Timestamp(year=int(year), month=int(month), day=int(day or 1))
    except ValueError:
        return pd.NaT


def period_column(df: pd.DataFrame):
    """数据自己的期间列: (列名, 每行的日期 Series)。认的是单元格的值 (2026-10-01 / 2026/10/1 / 2026年10月1日 /
    2026-10), 不看列名; 八成以上的非空值是日期才算。没有 → (None, None)。"""
    for col in df.columns:
        column = df[col]
        if pd.api.types.is_datetime64_any_dtype(column):
            dates = column
        elif column.dtype == object:
            dates = pd.to_datetime(column.map(_cell_date), errors="coerce")
            filled = int(column.notna().sum())
            if filled < 2 or dates.notna().sum() / filled < 0.8:
                continue
        else:
            continue
        if dates.notna().sum() >= 2:
            return col, dates
    return None, None


def _period_lines(df: pd.DataFrame, id_cols) -> List[str]:
    """把「这份数据盖哪段时间」写明白, 多个月时给出各月小计。

    没有这几行时, 模型只看得到前 20 个日期 (长表里全是第一个月) 和整张表的总计, 会把全期合计说成第一个月的
    (2026-12-13 实测: 10-01 至 11-29 的 148,500 被写成「10月总销售额」, 11-29 的 3,950 被写成 10 月)。
    """
    col, dates = period_column(df)
    if col is None:
        return []
    valid = dates.dropna()
    months = valid.dt.strftime("%Y-%m")
    month_list = sorted(months.unique())
    lines = [
        f"- 数据期间({col}): {valid.min():%Y-%m-%d} 至 {valid.max():%Y-%m-%d}, 共 {valid.dt.normalize().nunique()} 个日期, "
        f"跨 {len(month_list)} 个月 ({'、'.join(month_list[:12])}{' 等' if len(month_list) > 12 else ''})。"
        "下面各列的总计/均值/最大/最小都是这整段期间的, 不是其中某一个月的"
    ]
    numeric_cols = [c for c in df.select_dtypes(include=[np.number]).columns if c not in id_cols][:8]
    for num in numeric_cols:
        values = df[num]
        if values.dropna().empty:
            continue
        top, bottom = values.idxmax(), values.idxmin()
        where = []
        if pd.notna(dates.get(top)):
            where.append(f"最大值 {values[top]:,.2f} 在 {dates[top]:%Y-%m-%d}")
        if pd.notna(dates.get(bottom)):
            where.append(f"最小值 {values[bottom]:,.2f} 在 {dates[bottom]:%Y-%m-%d}")
        if 2 <= len(month_list) <= 12:
            grouped = values.groupby(months).agg(["sum", "count"])
            per_month = ", ".join(f"{m}={grouped.loc[m, 'sum']:,.2f}({int(grouped.loc[m, 'count'])}行)"
                                  for m in month_list if m in grouped.index)
            lines.append(f"- {num}按月合计: {per_month}" + (f"; {'; '.join(where)}" if where else ""))
        elif where:
            lines.append(f"- {num}: {'; '.join(where)}")
    return lines


def prepare_data_summary(df: pd.DataFrame, field_meta=None, *, include_examples=True) -> str:
    """Prepare enriched data summary for LLM.

    field_meta 给出时, 标识列 (编码/批号, 字段角色不是指标) 不做总计/均值/首尾变化, 样本里按文本写,
    否则 22002 会被写成「最大=260,403.00」, 小模型照抄成带千分位的编码。
    """
    from smartbi.services.row_level_qa import hash_escaped_column, identifier_columns, strip_code_hash
    id_cols = identifier_columns([str(c) for c in df.columns], field_meta, df)
    roles = {f.get("original_name"): f for f in (field_meta or [])}
    hash_cols = {humanize_col(c) for c in id_cols if hash_escaped_column(df[c], roles.get(c))}
    df = humanize_df_columns(df)
    id_cols = {humanize_col(c) for c in id_cols}
    meaningful_cols = [c for c in df.columns if not is_placeholder_col(c)]
    df = df[meaningful_cols]

    summary_parts = [
        f"- 数据行数: {len(df)}",
        f"- 数据列 ({len(df.columns)}个): {', '.join(df.columns.tolist()[:15])}",
    ]

    text_cols = df.select_dtypes(include=['object']).columns
    if len(text_cols) > 0:
        label_col = text_cols[0]
        labels = df[label_col].dropna().unique().tolist()
        if labels:
            # 只列得下前 20 个时要说明, 否则模型会把「列出来的」当成「全部」
            shown = f", 共{len(labels)}个, 这里只列前20个" if len(labels) > 20 else ""
            summary_parts.append(
                f"- 数据项目({label_col}{shown}): {', '.join(str(l) for l in labels[:20])}"
            )
    summary_parts.extend(_period_lines(df, id_cols))

    numeric_cols = df.select_dtypes(include=[np.number]).columns
    for col in [c for c in numeric_cols if c not in id_cols][:8]:
        values = df[col].dropna()
        if len(values) == 0:
            continue
        parts = [
            f"总计={values.sum():,.2f}", f"均值={values.mean():,.2f}",
            f"中位数={values.median():,.2f}", f"最大={values.max():,.2f}",
            f"最小={values.min():,.2f}",
        ]
        if len(values) >= 3:
            first, last = values.iloc[0], values.iloc[-1]
            if abs(first) > 1e-6:
                change_pct = ((last - first) / abs(first)) * 100
                parts.append(f"首尾变化={change_pct:+.1f}%")
        summary_parts.append(f"- {col}: {', '.join(parts)}")

    if include_examples and len(df) > 0:
        sample_df = df.head(3).astype(object)
        for c in id_cols & set(sample_df.columns):
            _strip = c in hash_cols
            sample_df[c] = sample_df[c].map(
                lambda v: str(int(v)) if isinstance(v, float) and v == v and v == int(v)
                else (strip_code_hash(v) if _strip and isinstance(v, str) else v))
        sample_rows = sample_df.to_dict('records')
        sample_text = json.dumps(sample_rows, ensure_ascii=False, default=str)
        if len(sample_text) < 1500:
            summary_parts.append(f"\n样本数据(前3行):\n{sample_text}")

    return "\n".join(summary_parts)


def prepare_metrics_summary(metrics: List[dict]) -> str:
    """Prepare metrics summary text for LLM."""
    summary_parts: List[str] = []
    for m in metrics:
        if m.get("success") and m.get("value") is not None:
            summary_parts.append(
                f"- {m.get('name', m.get('metric'))}: {m.get('value'):,.2f}{m.get('unit', '')}"
            )
    return "\n".join(summary_parts)


def compute_statistical_digest(df: pd.DataFrame) -> str:
    """Pre-compute key statistical digest (MoM change, share ranking, outliers)
    as prompt 'ingredients' for LLM."""
    df = humanize_df_columns(df)
    parts: List[str] = []

    numeric_cols = [
        c for c in df.select_dtypes(include=[np.number]).columns.tolist()
        if not re.match(
            r'^(Column_\d+|指标\d+|Unnamed|Unnamed:\s*\d+)$', str(c), re.IGNORECASE,
        )
    ]
    text_cols = df.select_dtypes(include=['object']).columns

    if not numeric_cols:
        return ""

    parts.append("## 预计算统计摘要")

    # 1. Month-over-month change
    monthly_cols = [
        c for c in numeric_cols
        if pd.to_datetime(c, errors='coerce', format='%Y-%m-%d') is not pd.NaT
        or any(p in str(c) for p in ['月', '年', 'Q', 'q'])
    ]

    if len(monthly_cols) >= 2 and len(text_cols) > 0:
        label_col = text_cols[0]
        mom_parts: List[str] = []
        for _, row in df.head(10).iterrows():
            label = str(row.get(label_col, '')).strip()
            if not label:
                continue
            vals = []
            for mc in monthly_cols:
                v = row.get(mc)
                if pd.notna(v) and isinstance(v, (int, float)):
                    vals.append((str(mc), float(v)))
            if len(vals) >= 2:
                prev_name, prev_val = vals[-2]
                curr_name, curr_val = vals[-1]
                if abs(prev_val) > 1e-6:
                    mom_pct = ((curr_val - prev_val) / abs(prev_val)) * 100
                    mom_parts.append(
                        f"  {label}: {curr_name}环比{mom_pct:+.1f}% "
                        f"({prev_val:,.0f} -> {curr_val:,.0f})"
                    )
        if mom_parts:
            parts.append("### 环比变化（最近两期）")
            parts.extend(mom_parts[:8])

    # 2. Share ranking (first numeric column)
    if len(numeric_cols) >= 1 and len(text_cols) > 0:
        label_col = text_cols[0]
        first_num_col = numeric_cols[0]
        valid_rows = df[[label_col, first_num_col]].dropna()
        valid_rows = valid_rows[
            valid_rows[first_num_col].apply(lambda x: isinstance(x, (int, float)) and x != 0)
        ]
        if len(valid_rows) >= 3:
            total = valid_rows[first_num_col].sum()
            if abs(total) > 1e-6:
                sorted_rows = valid_rows.sort_values(first_num_col, ascending=False).head(5)
                rank_parts: List[str] = []
                for _, row in sorted_rows.iterrows():
                    val = row[first_num_col]
                    pct = (val / abs(total)) * 100
                    rank_parts.append(f"  {row[label_col]}: {val:,.0f} (占{pct:.1f}%)")
                if rank_parts:
                    parts.append(f"### 占比排序（按{first_num_col}降序，前5）")
                    parts.extend(rank_parts)

    # 3. Outlier detection (>2 std from mean)
    anomaly_parts: List[str] = []
    for col in numeric_cols[:6]:
        values = df[col].dropna()
        values = values[values.apply(lambda x: isinstance(x, (int, float)))]
        if len(values) < 5:
            continue
        mean_val = values.mean()
        std_val = values.std()
        if std_val == 0 or abs(mean_val) < 1e-6:
            continue
        outliers = values[abs(values - mean_val) > 2 * std_val]
        for idx in outliers.index[:2]:
            val = outliers[idx]
            dev = ((val - mean_val) / abs(mean_val)) * 100
            direction = "高于" if val > mean_val else "低于"
            row_label = ""
            if len(text_cols) > 0:
                try:
                    row_label = f" ({df.loc[idx, text_cols[0]]})"
                except Exception:
                    pass
            anomaly_parts.append(
                f"  {col}{row_label}: {val:,.0f}, {direction}均值{abs(dev):.0f}%"
            )

    if anomaly_parts:
        parts.append("### 异常值（偏离均值>2倍标准差）")
        parts.extend(anomaly_parts[:6])

    return "\n".join(parts) if len(parts) > 1 else ""

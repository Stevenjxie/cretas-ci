from __future__ import annotations
"""
LLM-Based Field Detector Service

Dynamically detects field types using LLM instead of hardcoded regex patterns.
Implements "LLM detection + cache" pattern for efficiency.

Features:
1. LLM-powered semantic type recognition
2. Structure-based caching to reduce API calls
3. Automatic chart role assignment
4. Explicit unknown fields when mapping is unavailable
"""
import hashlib
import json
import logging
import time
from dataclasses import dataclass, field
from typing import Any, Dict, List, Literal, Optional

import pandas as pd
from common.utils.json_parser import robust_json_parse

from pydantic import BaseModel, ConfigDict, Field, ValidationError

logger = logging.getLogger(__name__)


@dataclass
class FieldDetectionResult:
    """
    LLM-based field detection result.

    Attributes:
        field_name: Original column name
        data_type: Detected data type (string, integer, float, date, boolean)
        semantic_type: Business semantic type (amount, quantity, date, category, etc.)
        chart_role: Recommended chart role (dimension, measure, time, series)
        confidence: Detection confidence (0.0-1.0)
        description: LLM's description of the field
        sample_values: Sample values from the column
        statistics: Statistics for numeric fields
    """
    field_name: str
    data_type: str
    semantic_type: str
    chart_role: str
    confidence: float = 0.8
    description: str = ""
    sample_values: List[Any] = field(default_factory=list)
    statistics: Optional[Dict[str, float]] = None
    nullable: bool = False
    null_count: int = 0
    unique_count: int = 0
    unique_values: Optional[List[Any]] = None
    source: str = "llm"

    def to_dict(self) -> Dict[str, Any]:
        """Convert to dictionary for JSON serialization"""
        return {
            "fieldName": self.field_name,
            "dataType": self.data_type,
            "semanticType": self.semantic_type,
            "chartRole": self.chart_role,
            "source": self.source,
            "confidence": self.confidence,
            "description": self.description,
            "sampleValues": self.sample_values,
            "statistics": self.statistics,
            "nullable": self.nullable,
            "nullCount": self.null_count,
            "uniqueCount": self.unique_count,
            "uniqueValues": self.unique_values
        }


@dataclass
class FieldCacheEntry:
    """Cache entry for field detection results"""
    cache_key: str
    results: List[FieldDetectionResult]
    created_at: float
    accessed_at: float
    access_count: int = 1


class FieldDetectionCache:
    """
    Cache for field detection results.

    Uses column structure signature for cache keys,
    allowing same-structure files to reuse detection results.
    """

    def __init__(self, ttl_seconds: int = 3600, max_entries: int = 500):
        self._cache: Dict[str, FieldCacheEntry] = {}
        self._ttl_seconds = ttl_seconds
        self._max_entries = max_entries

    def _generate_structure_key(
        self,
        columns: List[str],
        sample_types: Optional[List[str]] = None
    ) -> str:
        """Generate cache key from column names and value types."""
        # The result also contains unmapped columns beyond the prompt window.
        signature = json.dumps([columns, sample_types], ensure_ascii=False)

        return hashlib.md5(signature.encode()).hexdigest()[:16]

    def get(
        self,
        columns: List[str],
        sample_types: Optional[List[str]] = None
    ) -> Optional[List[FieldDetectionResult]]:
        """Get cached detection results if available."""
        cache_key = self._generate_structure_key(columns, sample_types)
        entry = self._cache.get(cache_key)

        if entry is None:
            return None

        if time.time() - entry.created_at > self._ttl_seconds:
            del self._cache[cache_key]
            return None

        entry.accessed_at = time.time()
        entry.access_count += 1

        logger.debug(f"Field detection cache hit: {cache_key}")
        return entry.results

    def set(
        self,
        columns: List[str],
        results: List[FieldDetectionResult],
        sample_types: Optional[List[str]] = None
    ) -> str:
        """Cache field detection results."""
        cache_key = self._generate_structure_key(columns, sample_types)

        entry = FieldCacheEntry(
            cache_key=cache_key,
            results=results,
            created_at=time.time(),
            accessed_at=time.time()
        )

        self._cache[cache_key] = entry

        if len(self._cache) > self._max_entries:
            self._evict_old_entries()

        logger.debug(f"Field detection cached: {cache_key}")
        return cache_key

    def _evict_old_entries(self):
        """Remove oldest entries when cache is full."""
        if len(self._cache) <= self._max_entries:
            return

        sorted_keys = sorted(
            self._cache.keys(),
            key=lambda k: self._cache[k].accessed_at
        )

        to_remove = max(1, len(sorted_keys) // 10)
        for key in sorted_keys[:to_remove]:
            del self._cache[key]

    def get_stats(self) -> Dict[str, Any]:
        """Get cache statistics."""
        now = time.time()
        active = [e for e in self._cache.values()
                  if now - e.created_at < self._ttl_seconds]

        return {
            "total_entries": len(self._cache),
            "active_entries": len(active),
            "total_hits": sum(e.access_count - 1 for e in self._cache.values())
        }

    def clear(self):
        """Clear all cache entries."""
        self._cache.clear()


class _Mapping(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True, allow_inf_nan=False)
    field_name: str = Field(min_length=1)
    semantic_type: Literal[
        "amount", "quantity", "percentage", "date", "category", "geography",
        "product", "customer", "id", "name", "text", "unknown", "unmapped",
    ]
    chart_role: Literal["dimension", "measure", "time", "series", "tooltip", "unmapped"]
    confidence: float = Field(ge=0, le=1)
    description: str = ""


class _MappingResponse(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    fields: list[_Mapping]


class LLMFieldDetector:
    """
    LLM-based field detector.

    Uses LLM to dynamically understand column semantics instead of
    relying on hardcoded regex patterns.

    Workflow:
    1. Calculate basic data types (numeric check, date check)
    2. Check cache for existing semantic detection
    3. If cache miss, call LLM for semantic detection
    4. Cache the result for future use
    """

    SYSTEM_PROMPT = """你是一个专业的数据分析师，擅长识别数据列的语义类型。

分析每个列的名称和样本数据，判断：
1. 语义类型 (semantic_type): 这列数据在业务中代表什么
2. 图表角色 (chart_role): 这列在图表中应该扮演什么角色
3. 描述: 简短说明这列的含义

语义类型 (semantic_type) 可选值：
- amount: 金额类（销售额、收入、成本、价格等）
- quantity: 数量类（件数、个数、订单数等）
- percentage: 百分比/比率（增长率、完成率、占比等）
- date: 日期/时间维度
- category: 分类维度（产品类别、渠道、部门等）
- geography: 地理维度（地区、城市、省份等）
- product: 产品维度
- customer: 客户维度
- id: 标识符/编码
- name: 名称类（产品名、客户名等）
- text: 其他文本
- unknown: 无法确定

图表角色 (chart_role) 可选值：
- dimension: 维度（用于X轴、分组、筛选）
- measure: 度量（用于Y轴、数值计算）
- time: 时间轴
- series: 系列分组
- tooltip: 辅助信息

请返回JSON格式：
{
    "fields": [
        {
            "field_name": "列名",
            "semantic_type": "语义类型",
            "chart_role": "图表角色",
            "confidence": 0.0-1.0,
            "description": "简短描述"
        }
    ]
}"""

    def __init__(self):
        self._settings = None
        self._client = None
        self._cache = FieldDetectionCache()

    @property
    def settings(self):
        if self._settings is None:
            from config import get_settings
            self._settings = get_settings()
        return self._settings

    @property
    def client(self):
        from common.llm_client import get_llm_http_client
        return get_llm_http_client()

    async def detect_fields(
        self,
        headers: List[str],
        rows: List[List[Any]],
        use_cache: bool = True
    ) -> List[FieldDetectionResult]:
        """
        Detect field types for all columns.

        Args:
            headers: Column headers
            rows: Data rows
            use_cache: Whether to use caching

        Returns:
            List of FieldDetectionResult
        """
        if not headers:
            return []

        df = pd.DataFrame(rows, columns=headers)

        # P0 出境脱敏: 注册敏感列真名 → 共享客户端包装层在出境时占位 (输出是字段元数据, 无需还原).
        from common.llm_redactor import register_df_for_egress
        register_df_for_egress(df)

        # Step 1: Calculate basic data types and statistics
        basic_info = self._analyze_basic_types(df)
        sample_types = [info["data_type"] for info in basic_info.values()]

        # Step 2: Check cache
        if use_cache and self.settings.llm_api_key:
            cached = self._cache.get(headers, sample_types)
            if cached:
                # Update statistics from current data
                for result in cached:
                    if result.field_name in basic_info:
                        info = basic_info[result.field_name]
                        result.statistics = info.get("statistics")
                        result.sample_values = info.get("sample_values", [])
                        result.null_count = info.get("null_count", 0)
                        result.unique_count = info.get("unique_count", 0)
                logger.info(f"Field detection from cache: {len(cached)} fields")
                return cached

        if self.settings.llm_api_key:
            try:
                results = await self._detect_with_llm(df, headers, basic_info)
            except Exception as exc:
                logger.warning("Field mapping unavailable (%s)", type(exc).__name__)
            else:
                if use_cache and any(r.source == "llm" for r in results):
                    self._cache.set(headers, results, sample_types)
                return results

        return self._detect_with_rules(headers, basic_info)

    def _analyze_basic_types(self, df: pd.DataFrame) -> Dict[str, Dict[str, Any]]:
        """Analyze basic data types and calculate statistics."""
        result = {}

        # Handle duplicate column names by using iloc
        columns = list(df.columns)
        for idx, col in enumerate(columns):
            # Use iloc to handle duplicate column names
            values = df.iloc[:, idx]

            # Ensure we have a Series, not a DataFrame
            if isinstance(values, pd.DataFrame):
                values = values.iloc[:, 0]

            sample = values.dropna().head(100)

            # Detect basic data type
            data_type = self._detect_data_type(sample)

            # Calculate statistics for numeric columns
            statistics = None
            if data_type in ("integer", "float"):
                numeric = pd.to_numeric(values, errors='coerce')
                if not numeric.isna().all():
                    statistics = {
                        "min": float(numeric.min()) if pd.notna(numeric.min()) else None,
                        "max": float(numeric.max()) if pd.notna(numeric.max()) else None,
                        "mean": float(numeric.mean()) if pd.notna(numeric.mean()) else None,
                        "sum": float(numeric.sum()) if pd.notna(numeric.sum()) else None,
                        "std": float(numeric.std()) if pd.notna(numeric.std()) else None
                    }

            # Get unique values for low-cardinality columns
            unique_values = None
            unique_count = values.nunique()
            if unique_count <= 50 and data_type == "string":
                unique_values = values.dropna().unique().tolist()[:50]

            result[col] = {
                "data_type": data_type,
                "statistics": statistics,
                "sample_values": sample.head(5).tolist(),
                "null_count": int(values.isna().sum()),
                "unique_count": int(unique_count),
                "unique_values": unique_values,
                "nullable": values.isna().any()
            }

        return result

    def _detect_data_type(self, sample: pd.Series) -> str:
        """Detect basic data type from sample values."""
        if sample.empty:
            return "unknown"

        # Check boolean
        unique_lower = set(str(v).lower() for v in sample.dropna())
        if unique_lower.issubset({'true', 'false', '1', '0', 'yes', 'no', '是', '否'}):
            return "boolean"

        # Check numeric
        numeric_sample = pd.to_numeric(sample, errors='coerce')
        if numeric_sample.notna().sum() > len(sample) * 0.8:
            non_null = numeric_sample.dropna()
            if len(non_null) > 0 and (non_null == non_null.astype(int)).all():
                return "integer"
            return "float"

        # Check date
        if self._check_date_patterns(sample):
            return "date"

        try:
            parsed_dates = pd.to_datetime(sample, errors='coerce')
            if parsed_dates.notna().sum() > len(sample) * 0.8:
                valid_dates = parsed_dates.dropna()
                if len(valid_dates) > 0:
                    min_year = valid_dates.min().year
                    max_year = valid_dates.max().year
                    if 1900 <= min_year <= 2100 and 1900 <= max_year <= 2100:
                        return "date"
        except Exception:
            pass

        return "string"

    def _check_date_patterns(self, sample: pd.Series) -> bool:
        """Check if sample values match date patterns."""
        import re

        date_patterns = [
            r'\d{4}年\d{1,2}月',
            r'\d{4}[-/]\d{1,2}[-/]\d{1,2}',
            r'\d{4}[-/]\d{1,2}',
            r'FY\d{4}',
            r'Q[1-4]\s*\d{4}',
            r'\d{4}\s*Q[1-4]',
        ]

        match_count = 0
        total = 0

        for value in sample.dropna():
            str_val = str(value).strip()
            if not str_val:
                continue
            total += 1
            for pattern in date_patterns:
                if re.search(pattern, str_val, re.IGNORECASE):
                    match_count += 1
                    break

        return total > 0 and match_count / total > 0.5

    async def _detect_with_llm(
        self,
        df: pd.DataFrame,
        headers: List[str],
        basic_info: Dict[str, Dict[str, Any]]
    ) -> List[FieldDetectionResult]:
        """Call LLM to detect semantic types."""

        # Build prompt
        columns_desc = []
        for col in headers[:30]:  # Limit columns
            info = basic_info.get(col, {})
            data_type = info.get("data_type", "unknown")
            samples = info.get("sample_values", [])[:3]
            unique_count = info.get("unique_count", 0)

            desc = f"- {col} (类型={data_type}, 唯一值数={unique_count}, 样本={samples})"
            columns_desc.append(desc)

        prompt = f"""请分析以下数据列，识别每列的语义类型和图表角色。

列信息:
{chr(10).join(columns_desc)}

请返回JSON格式的分析结果。"""

        # Call LLM via multi-provider router (SLOT.MAPPER — field semantic
        # mapping). Shares the free-first chain + circuit-breaker + free-tier
        # fallback; the model field is injected per-slot by call_chain.
        from common.llm_router import call_chain, SLOT
        from common.llm_metrics import llm_caller_context

        payload = {
            "messages": [
                {"role": "system", "content": self.SYSTEM_PROMPT + (
                    "\n仅返回符合以下 JSON Schema 的对象。仅使用所列字段，每列最多一次，"
                    "未识别列可省略或标为 unmapped。\n"
                    + json.dumps(_MappingResponse.model_json_schema(), ensure_ascii=False)
                )},
                {"role": "user", "content": prompt}
            ],
            "temperature": 0.3,
            "max_tokens": 2000,
            "enable_thinking": False
        }

        with llm_caller_context("field_detector_llm"):
            for attempt in range(2):
                try:
                    response = await call_chain(SLOT.MAPPER, payload)
                except Exception as exc:
                    logger.warning("MAPPER unavailable (attempt %d, %s)", attempt + 1, type(exc).__name__)
                    continue
                try:
                    content = response["choices"][0]["message"]["content"]
                    if not isinstance(content, str):
                        raise ValueError("expected JSON text")
                    data = robust_json_parse(content)
                    validated = _MappingResponse.model_validate(data)
                    allowed = set(headers[:30])
                    mapped = {}
                    for item in validated.fields:
                        if item.field_name in allowed and item.field_name not in mapped:
                            mapped[item.field_name] = item
                    invalid = len(validated.fields) - len(mapped)
                    if invalid:
                        logger.warning("MAPPER dropped %d unknown or duplicate field_name entries", invalid)
                        if invalid * 2 > len(validated.fields):
                            raise ValueError("field_name must be unique and from the supplied columns")
                    return self._field_results(headers, basic_info, mapped)
                except ValidationError as exc:
                    error = exc.errors(include_input=False, include_url=False)[0]
                    reason = f"{error['loc']}: {error['msg']}"
                except ValueError as exc:
                    reason = str(exc)
                except (KeyError, IndexError, TypeError):
                    reason = "missing message content"
                logger.warning("MAPPER validation failed (attempt %d)", attempt + 1)
                if not attempt:
                    payload = {**payload, "messages": [
                        *payload["messages"], {"role": "user", "content": f"JSON 校验失败，请修正：{reason}"}
                    ]}
        return self._detect_with_rules(headers, basic_info)

    def _detect_with_rules(self, headers, basic_info) -> List[FieldDetectionResult]:
        """Restore deterministic column inference without caching transport failures."""
        patterns = {
            "amount": ["金额", "销售", "收入", "成本", "价格", "amount", "sales", "revenue", "cost", "price"],
            "quantity": ["数量", "件数", "个数", "qty", "quantity", "count", "num"],
            "percentage": ["率", "比", "percent", "ratio", "rate", "%"],
            "date": ["日期", "时间", "月", "年", "date", "time", "month", "year", "period"],
            "category": ["类别", "分类", "类型", "category", "type", "class"],
            "geography": ["地区", "区域", "城市", "省", "region", "city", "area"],
            "product": ["产品", "商品", "物料", "product", "item", "sku"],
            "customer": ["客户", "顾客", "customer", "client"],
            "id": ["编号", "编码", "id", "code", "no"],
            "name": ["名称", "姓名", "name"]
        }

        mapped = {}
        for col in headers:
            info = basic_info[col]
            dtype = info["data_type"]
            semantic = next((key for key, words in patterns.items()
                             if any(word in col.lower() for word in words)), None)
            if dtype == "date":
                semantic = "date"
            elif not semantic:
                if dtype in ("integer", "float"):
                    semantic = "amount"
                elif dtype == "string":
                    semantic = "category" if info["unique_count"] < 20 else "name"
                else:
                    continue
            role = "dimension"
            if semantic in ("amount", "quantity", "percentage"):
                role = "measure"
            elif semantic == "id":
                role = "series"
            elif semantic == "name":
                role = "tooltip"
            mapped[col] = _Mapping(field_name=col, semantic_type=semantic, chart_role=role,
                                   confidence=0.6, description=f"规则识别：{semantic}")
        return self._field_results(headers, basic_info, mapped, source="rules")

    @staticmethod
    def _field_results(
        headers: List[str], basic_info: Dict[str, Dict[str, Any]], mapped: dict[str, _Mapping],
        source: str = "llm",
    ) -> List[FieldDetectionResult]:
        results = []
        for col in headers:
            info = basic_info.get(col, {})
            item = mapped.get(col)
            if item and (item.semantic_type in ("unknown", "unmapped") or item.chart_role == "unmapped"):
                item = None
            role = item.chart_role if item else "tooltip"
            if item:
                if info["data_type"] == "date" or item.semantic_type == "date":
                    role = "time"
                elif info["data_type"] in ("integer", "float") and item.semantic_type in (
                    "amount", "quantity", "percentage"
                ):
                    role = "measure"
            results.append(FieldDetectionResult(
                field_name=col,
                data_type=info.get("data_type", "string"),
                semantic_type=item.semantic_type if item else "unknown",
                chart_role=role,
                source=source if item else "unmapped",
                confidence=item.confidence if item else 0.0,
                description=item.description if item else "未识别",
                sample_values=info.get("sample_values", []),
                statistics=info.get("statistics"),
                nullable=info.get("nullable", False),
                null_count=info.get("null_count", 0),
                unique_count=info.get("unique_count", 0),
                unique_values=info.get("unique_values")
            ))
        return results

    def get_cache_stats(self) -> Dict[str, Any]:
        """Get cache statistics."""
        return self._cache.get_stats()

    def clear_cache(self):
        """Clear the detection cache."""
        self._cache.clear()

    async def close(self):
        """No-op: shared client lifecycle managed by main.py lifespan"""


# Global instance
_detector: Optional[LLMFieldDetector] = None


def get_field_detector() -> LLMFieldDetector:
    """Get or create global field detector instance."""
    global _detector
    if _detector is None:
        _detector = LLMFieldDetector()
    return _detector


async def detect_fields(
    headers: List[str],
    rows: List[List[Any]],
    use_cache: bool = True
) -> List[FieldDetectionResult]:
    """
    Convenience function to detect field types.

    Args:
        headers: Column headers
        rows: Data rows
        use_cache: Whether to use caching

    Returns:
        List of FieldDetectionResult
    """
    detector = get_field_detector()
    return await detector.detect_fields(headers, rows, use_cache)

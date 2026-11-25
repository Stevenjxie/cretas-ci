"""UPLOAD_ANALYSIS: 决策层的一个能力候选 (B355-S1A)。

只在请求带了「Java 已验证归属」的上传源 (IntentMatchRequest.uploadSource) 时才存在;
没有上传源时候选集里没有它, 决策层看不到、也选不到。选不选完全由决策模型定:
这里没有句子规则、没有词表, 只给模型一行能力描述。

⛔ 描述里不放表头 / 取值 / 文件名: 上传表的内容不进决策层 (保密工厂的脱敏由上传分析流自己负责)。
"""
from __future__ import annotations

from typing import Any, Dict, List, Optional

UPLOAD_ANALYSIS_CODE = "UPLOAD_ANALYSIS"

_NAME = "分析已选上传表格"
_DESCRIPTION = (
    "对用户当前已选定的那张上传表格里的数据做提问和分析（统计、占比、排序、对比、趋势等）。"
    "问题是在问本厂系统里已有的业务数据时不要选它。"
)


def upload_analysis_row(factory_id: str, business_type: str) -> Dict[str, Any]:
    """合成的候选行: 读能力 (无敏感级别、无权限码), 不是写意图。"""
    return {
        "id": UPLOAD_ANALYSIS_CODE,
        "intent_code": UPLOAD_ANALYSIS_CODE,
        "intent_name": _NAME,
        "description": _DESCRIPTION,
        "keywords": "[]",
        "intent_category": "UPLOAD",
        "business_type": (business_type or "FACTORY").upper(),
        "factory_id": factory_id,
        "is_active": True,
        "sensitivity_level": "LOW",
    }


def without_upload_candidate(rows: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
    """旧的 5-8 级路径看不到上传候选: 决策层给不出时不能默认抢进上传表。"""
    return [r for r in rows if str(r.get("intent_code")) != UPLOAD_ANALYSIS_CODE]


def has_upload_candidate(rows: Optional[List[Dict[str, Any]]]) -> bool:
    return any(str(r.get("intent_code")) == UPLOAD_ANALYSIS_CODE for r in (rows or []))


def upload_first(codes: List[str], limit: int) -> List[str]:
    """上传候选放最前再按上限截断: 选项表按前 k-特殊选项数个截取, 放末尾会被静默截掉。"""
    return list(dict.fromkeys([UPLOAD_ANALYSIS_CODE, *codes]))[: max(int(limit), 1)]

"""决策层自己说给用户的固定话术 (以上都不是 / 取消 / 先问清楚 / 可查的数据), 按本次请求的语言取 (WEIMEI-ASK-1212)。

话术不写在代码里: 每种语言一份 ``common/ai_output_<locale>.json`` 的 ``decisionReplies``。
加一种语言 = 在 ``common/locales.json`` 登记 + 写那种语言的 ``ai_output_<code>.json``; 缺的键按 locales.json 的
fallback 链回落到中文, 不改代码。

语言来自 Java 转发的 ``Accept-Language`` (``RequestLocaleContext`` 每次识别请求都带), 由 ``ai/api.py`` 在一次识别
开始时绑到 :data:`REPLY_LOCALE`; 没绑 (离线评测 / 单测直接调编排器) = 默认语言, 与改动前逐字相同。
⛔ 这里只决定「用哪种语言说」, 不参与识别、不改候选、不改执行与否。
"""
from __future__ import annotations

from contextvars import ContextVar
from typing import Optional

from common.ai_output_language import PROFILES
from common.locale import DEFAULT_LANGUAGE, LOCALES

REPLY_LOCALE: ContextVar[str] = ContextVar("ai_decision_reply_locale", default=DEFAULT_LANGUAGE)


def reply_text(key: str, locale: Optional[str] = None, **values: str) -> str:
    """取 ``key`` 的话术; ``locale`` 不给就用本次请求绑定的语言。缺键按 fallback 链回落, 全链都缺 ⇒ KeyError (不编)。"""
    code: Optional[str] = locale or REPLY_LOCALE.get()
    seen = set()
    while code and code not in seen:
        seen.add(code)
        template = ((PROFILES.get(code) or {}).get("decisionReplies") or {}).get(key)
        if template:
            return template.format(**values) if values else template
        code = (LOCALES.get(code) or {}).get("fallback") or (DEFAULT_LANGUAGE if code != DEFAULT_LANGUAGE else None)
    raise KeyError(f"decision reply {key!r} missing in every locale")


def join_names(names) -> str:
    return reply_text("listSeparator").join(names)


__all__ = ["REPLY_LOCALE", "join_names", "reply_text"]

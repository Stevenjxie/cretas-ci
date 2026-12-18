"""Inspect the actual insight request without contacting the KB or a model."""
import asyncio
from unittest.mock import AsyncMock

import pandas as pd
import pytest

from smartbi.services.insights import generator


@pytest.mark.parametrize("rows", [10, 50, 200])
@pytest.mark.parametrize("locale,language", [
    ("zh-CN", "中文"), ("it-IT", "Italian"), ("en-US", "English"),
])
def test_insight_prompt_language(monkeypatch, rows, locale, language):
    call = AsyncMock(return_value="")
    monkeypatch.setattr(generator.llm, "call_llm", call)
    monkeypatch.setattr(generator.sc, "get_food_kb_context_with_timeout", AsyncMock(return_value=""))
    service = object.__new__(generator.InsightGenerator)
    service.model_override = None
    frame = pd.DataFrame({"quantity": range(rows)})
    asyncio.run(service._generate_llm_insights(frame, [], [], None, locale=locale))
    call.assert_awaited_once()
    system = call.await_args.args[1]
    assert "数字引用铁律" in system and "executive_summary" in system
    if locale == "zh-CN":
        assert "翻译为中文" in system
        assert "Write all user-visible prose" not in system
    else:
        assert f"Write all user-visible prose in {language} ({locale})" in system
        assert "翻译为中文" not in system
        assert "使用中文" not in system
        assert "{language_rule}" not in system
        assert "列名和月份名称均使用指定的输出语言" in system

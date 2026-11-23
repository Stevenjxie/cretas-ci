"""Localized follow-up suggestions from the factory analysis HTTP route."""
import pytest

from .test_detail_api import clean_details  # noqa: F401
from .test_native_relative_period import analysis_cache, ask, harness  # noqa: F401

pytestmark = pytest.mark.asyncio


@pytest.mark.parametrize("locale,prompts,clarification", [
    ("zh-CN", ["再看质量指标", "换一个分析维度", "查看更多图表"],
     ["请指定一个明确的产品名称或SKU", "取消本轮分析"]),
    ("en-US", ["Show quality metrics", "Analyze a different dimension", "Show more charts"],
     ["Specify a product name or SKU", "Cancel this analysis"]),
    ("it-IT", ["Mostra gli indicatori di qualità", "Analizza un'altra dimensione", "Mostra altri grafici"],
     ["Specifica un nome di prodotto o uno SKU", "Annulla questa analisi"]),
])
async def test_followups_use_request_language_in_first_and_subsequent_turns(locale, prompts, clarification, analysis_cache):
    first = await ask("今天产量多少", locale=locale)
    second = await ask("今天产量多少", locale=locale, contextId=first["contextId"])
    assert first["status"] == second["status"] == "answered"
    assert first["followUpQuestions"] == second["followUpQuestions"] == prompts

    pending = await ask("今天产量多少", locale=locale, analysisSubject="product-absent")
    repeated = await ask("今天产量多少", locale=locale, analysisSubject="product-absent",
                         contextId=pending["contextId"])
    assert pending["status"] == repeated["status"] == "clarification"
    assert pending["followUpQuestions"] == repeated["followUpQuestions"] == clarification


@pytest.mark.parametrize("locale", ["zh-CN", "en-US", "it-IT"])
async def test_without_suggestions_followups_remain_empty(locale, analysis_cache):
    result = await ask("今天库存多少", locale=locale)
    assert result["status"] == "answered"
    assert result["followUpQuestions"] == []


def test_suggested_cancel_prompt_cancels_in_every_language():
    from smartbi.services.factory_charts import conversation
    from smartbi.services.insights.answer_language import factory_analysis_prompts

    for locale in ("zh-CN", "en-US", "it-IT"):
        assert conversation.is_cancel(factory_analysis_prompts(locale, "cancel")[0])
    for question in ("How many orders were cancelled?", "Show cancelled orders", "Ordini annullati"):
        assert not conversation.is_cancel(question)

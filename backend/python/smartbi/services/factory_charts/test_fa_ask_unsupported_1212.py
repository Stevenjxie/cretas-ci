"""BI-FA-ASK-1212: unsupported metrics / filters / write requests never get a silent partial answer.

The decision model (stubbed here) marks what the read-only catalogue cannot cover; the entry must say so.
"""
import json

import pytest

from common import llm_router
from . import conversation
from .test_b673_factory_analysis import business_rows  # noqa: F401
from .test_native_relative_period import ask, clean_details, harness  # noqa: F401

WRITE_NOTE = {
    'zh-CN': '这里只能查询，不能执行修改；需要修改请到对应页面或用 AI 助手。',
    'en-US': 'This page can only run queries and cannot make changes; to change data, use the relevant page or the AI assistant.',
    'it-IT': 'Qui è possibile solo consultare i dati, non modificarli; per modificare usa la pagina dedicata o l’assistente AI.',
}
WRITE_QUESTION = {
    'zh-CN': '10月生产了多少批，顺便把最新一批标记为已完成',
    'en-US': 'How many batches in October, and also mark the latest batch as completed',
    'it-IT': 'Quanti lotti in ottobre, e segna anche l’ultimo lotto come completato',
}
WRITE_TEXT = {'zh-CN': '把最新一批标记为已完成', 'en-US': 'mark the latest batch as completed',
              'it-IT': 'segna anche l’ultimo lotto come completato'}
BATCH_QUESTION = {
    'zh-CN': '10月一共生产了多少批，总产量多少公斤',
    'en-US': 'How many batches did we produce in October, and the total kg',
    'it-IT': 'Quanti lotti abbiamo prodotto in ottobre e quanti kg in totale',
}
BATCH_TEXT = {'zh-CN': '多少批', 'en-US': 'How many batches', 'it-IT': 'Quanti lotti'}
PRODUCTION_FAMILY = 'production.product-share'


def planner(monkeypatch, make_plan):
    seen = []

    async def call(_slot, payload, **_kwargs):
        body = json.loads(payload['messages'][1]['content'])
        if isinstance(body, list):
            decision = {'rankings': [{'id': item['id'], 'reason_code': item['allowed_reason_codes'][0]}
                                     for item in body]}
        else:
            seen.append({'system': payload['messages'][0]['content'], 'body': body})
            decision = make_plan(body['catalog'])
        return {'choices': [{'message': {'content': json.dumps(decision, ensure_ascii=False)}}]}

    monkeypatch.setattr(llm_router, 'call_chain', call)
    return seen


def production(catalog):
    return next(item['id'] for item in catalog if item['familyId'] == PRODUCTION_FAMILY)


def no_data(result):
    return not (result['selectedIds'] or result['recommendations'] or result['facts'])


@pytest.mark.parametrize('locale', ['zh-CN', 'en-US', 'it-IT'])
async def test_pure_write_request_is_refused_not_answered(business_rows, monkeypatch, locale):
    planner(monkeypatch, lambda _catalog: {'selected_ids': [], 'unsupported': 'write'})
    result = await ask(WRITE_QUESTION[locale], locale=locale, source='business', year=2026, periodType='all')
    assert result['status'] == 'unavailable'
    assert result['answer'] == WRITE_NOTE[locale]
    assert no_data(result)


@pytest.mark.parametrize('locale', ['zh-CN', 'en-US', 'it-IT'])
async def test_read_plus_write_answers_read_and_says_write_not_done(business_rows, monkeypatch, locale):
    planner(monkeypatch, lambda catalog: {'selected_ids': [production(catalog)], 'unsupportedPart': 'write',
                                          'unsupportedPartText': WRITE_TEXT[locale]})
    result = await ask(WRITE_QUESTION[locale], locale=locale, source='business', year=2026, periodType='all')
    assert result['status'] == 'answered' and result['selectedIds']
    assert WRITE_NOTE[locale] in result['answer']
    assert WRITE_NOTE[locale] in result['limitations']
    assert result['plannerMode']['unsupportedPart'] == 'write'


@pytest.mark.parametrize('locale', ['zh-CN', 'en-US', 'it-IT'])
async def test_missing_metric_is_named_not_silently_dropped(business_rows, monkeypatch, locale):
    planner(monkeypatch, lambda catalog: {'selected_ids': [production(catalog)], 'unsupportedPart': 'metric',
                                          'unsupportedPartText': BATCH_TEXT[locale]})
    result = await ask(BATCH_QUESTION[locale], locale=locale, source='business', year=2026, periodType='all')
    assert result['status'] == 'answered' and result['selectedIds']
    note = conversation.unsupported_part_note('metric', locale, BATCH_TEXT[locale])
    assert BATCH_TEXT[locale] in note and note in result['answer'] and note in result['limitations']


@pytest.mark.parametrize(('locale', 'question', 'condition'), [
    ('zh-CN', '2026年10月1日至31日线上渠道某客户毛利', '线上渠道'),
    ('en-US', 'Gross margin of one customer on the online channel, Oct 1 to Oct 31', 'online channel'),
    ('it-IT', 'Margine di un cliente sul canale online dal 1 al 31 ottobre', 'canale online'),
])
async def test_unsupported_filter_is_refused_not_swapped_for_another_metric(
        business_rows, monkeypatch, locale, question, condition):
    planner(monkeypatch, lambda _catalog: {'selected_ids': [], 'unsupported': 'filter',
                                           'unsupportedFilter': condition})
    result = await ask(question, locale=locale, source='business', year=2026, periodType='all')
    assert result['status'] == 'unavailable'
    assert result['answer'] == conversation.unsupported_scope_message('filter', locale, condition)
    assert condition in result['answer'] and no_data(result)


async def test_partial_filter_gets_a_note(business_rows, monkeypatch):
    planner(monkeypatch, lambda catalog: {'selected_ids': [production(catalog)], 'unsupportedPart': 'filter',
                                          'unsupportedPartText': '各产品'})
    result = await ask('各产品的生产量占总生产量的比例', source='business', year=2026, periodType='all')
    assert result['status'] == 'answered'
    assert '「各产品」' in result['answer'] and '无法应用' in result['answer']


async def test_prompt_tells_the_model_about_unsupported_parts_and_writes(business_rows, monkeypatch):
    seen = planner(monkeypatch, lambda catalog: {'selected_ids': [production(catalog)]})
    await ask('各产品的生产量占总生产量的比例', source='business', year=2026, periodType='all')
    system = seen[0]['system']
    assert 'unsupportedPart' in system and '"unsupported":"write"' in system and '毛利' in system
    assert '本页只读' in system and '不得假装已执行写操作' in system


async def test_ordinary_question_has_no_note(business_rows, monkeypatch):
    planner(monkeypatch, lambda catalog: {'selected_ids': [production(catalog)]})
    result = await ask('各产品的生产量占总生产量的比例', source='business', year=2026, periodType='all')
    assert result['status'] == 'answered' and result['selectedIds']
    assert 'unsupportedPart' not in result['plannerMode']
    assert WRITE_NOTE['zh-CN'] not in result['answer'] and '只回答了可提供的部分' not in result['answer']
    assert not any('无法' in item for item in result['limitations'])


async def test_part_text_not_in_question_is_not_echoed(business_rows, monkeypatch):
    planner(monkeypatch, lambda catalog: {'selected_ids': [production(catalog)], 'unsupportedPart': 'metric',
                                          'unsupportedPartText': '凭空编造的指标'})
    result = await ask('各产品的生产量占总生产量的比例', source='business', year=2026, periodType='all')
    assert '凭空编造的指标' not in result['answer'] and '只回答了可提供的部分' in result['answer']


async def test_invalid_part_kind_is_rejected_by_the_envelope_check(business_rows, monkeypatch):
    planner(monkeypatch, lambda catalog: {'selected_ids': [production(catalog)], 'unsupportedPart': 'bogus'})
    result = await ask('各产品的生产量占总生产量的比例', source='business', year=2026, periodType='all')
    assert result['plannerMode'].get('unsupportedPart') is None

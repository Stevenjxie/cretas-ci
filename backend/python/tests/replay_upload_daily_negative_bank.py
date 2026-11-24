"""Replay the existing QHJ question bank through the upload SSE path.

Run this module with PYTHONPATH pointing at either the baseline or candidate
backend/python, and compare stdout byte-for-byte. English and Italian are direct
translations of the bank's Chinese questions. No live model or data is used.
"""
import asyncio
import json
import sys
from pathlib import Path
from unittest.mock import AsyncMock

import pytest

from tests.analysis_cache_fixtures import MemoryCache
from tests.test_general_analysis_answer_grounding import fields
from tests.test_weimei_retest_r4 import ask


QHJ_TRANSLATIONS = (
    ("What are the ten best-selling dishes?", "Quali sono i dieci piatti più venduti?"),
    ("Which shop has the highest and lowest turnover?", "Quale negozio ha il fatturato più alto e quale il più basso?"),
    ("Which group of dishes contributes the most?", "Quale categoria di piatti contribuisce di più?"),
    ("Which dishes have the highest and lowest unit prices?", "Quali piatti hanno il prezzo unitario più alto e più basso?"),
    ("In which shops does the best-selling dish sell best?", "In quali negozi si vende di più il piatto più venduto?"),
    ("What is the overall average order value compared with the industry benchmark?", "Qual è lo scontrino medio e come si confronta con il dato di settore?"),
    ("Which shops have the highest and lowest average order value?", "Quali negozi hanno lo scontrino medio più alto e più basso?"),
    ("How does average order value vary by time slot?", "Come varia lo scontrino medio nelle diverse fasce orarie?"),
    ("Which month of the year had the highest turnover?", "In quale mese dell’anno il fatturato è stato più alto?"),
    ("Is turnover higher on weekends or weekdays?", "Il fatturato è maggiore nei fine settimana o nei feriali?"),
    ("Which time slot in a day is busiest?", "Qual è la fascia oraria più intensa in un giorno?"),
    ("How has turnover changed in the past three months?", "Come è cambiato il fatturato negli ultimi tre mesi?"),
    ("What is the overall rating?", "Qual è la valutazione complessiva?"),
    ("Which shop is rated lowest and where does it fall short?", "Quale negozio ha la valutazione più bassa e quali sono i suoi punti deboli?"),
    ("Which dishes are mentioned most often in the reviews?", "Quali piatti sono citati più spesso nelle recensioni?"),
    ("What is the complaint rate and what are the main complaints?", "Qual è il tasso di reclamo e quali sono i reclami principali?"),
    ("What is the cancellation rate and which shop has the highest rate?", "Qual è il tasso di annullamento e quale negozio ha il tasso più alto?"),
    ("What is the main reason for cancellations?", "Qual è la ragione principale degli annullamenti?"),
    ("What do giveaways cost, and have they been excessive?", "Quanto costano gli omaggi e sono stati eccessivi?"),
    ("What is the total balance on stored-value cards?", "Qual è il saldo totale delle carte prepagate?"),
    ("What share comes from member spending?", "Quale quota proviene dagli acquisti dei soci?"),
    ("Who are the top ten stored-value card holders?", "Chi sono i dieci maggiori titolari di carte prepagate?"),
    ("What shares come from dine-in and delivery?", "Quali sono le quote di consumo sul posto e consegna?"),
    ("Which channel has the highest average order value?", "Quale canale ha lo scontrino medio più alto?"),
    ("Which of the three channels (dine-in, Meituan or Ele.me) is growing fastest?", "Quale dei tre canali (sul posto, Meituan o Ele.me) cresce più rapidamente?"),
    ("Which shop is performing best?", "Quale negozio ha i risultati migliori?"),
    ("How far behind is the bottom shop from the leader?", "Quanto dista l’ultimo negozio dal primo?"),
    ("Which shop is growing fastest?", "Quale negozio cresce più rapidamente?"),
    ("Which dish should we promote most?", "Su quale piatto conviene puntare?"),
    ("Which types of customers are worth winning back?", "Quali tipi di clienti vale la pena riconquistare?"),
)
NEGATIVE_CONTROLS = (
    ("平均每单是多少？", "What is the average per order?", "Qual è la media per ordine?"),
    ("平均单价是多少？", "What is the average unit price?", "Qual è il prezzo unitario medio?"),
    ("最高单价是哪个产品？", "Which product has the highest unit price?", "Quale prodotto ha il prezzo unitario più alto?"),
)

ROWS = [
    {"日期": day, "产品名称": product, "产量": produced, "单价": price, "营业额": produced * price}
    for day, product, produced, price in [
        ("2026-08-01", "A", 12, 2), ("2026-08-01", "B", 5, 8), ("2026-08-03", "A", 7, 3),
    ]
]
RAW_PLAN = {"intent": "compute", "metrics": [{"name": "Price", "func": "mean", "col": "单价"}]}
MODEL_PROSE = {
    "zh-CN": "可按现有记录核对结果。",
    "en-US": "The result can be checked against the available records.",
    "it-IT": "Il risultato si può verificare usando i dati disponibili.",
}


async def replay(bank_path):
    chinese = json.loads(Path(bank_path).read_text(encoding="utf-8"))["qhj"]["main"]
    assert len(chinese) == len(QHJ_TRANSLATIONS) == 30
    questions = [
        (row["id"], row["q"], english, italian)
        for row, (english, italian) in zip(chinese, QHJ_TRANSLATIONS, strict=True)
    ] + [(f"control-{i}", *row) for i, row in enumerate(NEGATIVE_CONTROLS, start=1)]
    results = []
    for qid, *translations in questions:
        for locale, question in zip(MODEL_PROSE, translations, strict=True):
            with pytest.MonkeyPatch.context() as patch:
                cache = MemoryCache()
                patch.setattr("common.smartbi_analysis_cache.get_cache", lambda: cache)
                patch.setattr("smartbi.services.template_rag.cosine_topk", AsyncMock(return_value=[]))
                events, done, prompts, calls = await ask(
                    patch, question, {5301: (ROWS, fields(ROWS))}, sheet_id="5301",
                    post=True, locale=locale, plans=[RAW_PLAN], answer=MODEL_PROSE[locale],
                )
                assert done["success"] and not done.get("incomplete")
                assert done.get("source") != "upload_daily_rollup"
                for kind, payload in events:
                    if kind == "done":
                        payload.pop("processingTimeMs", None)
                        if payload.get("cacheToken"):
                            # Preserve the stable cache key and strip its random entry nonce.
                            payload["cacheToken"] = payload["cacheToken"].split(".", 1)[0]
                results.append([qid, locale, question, events, bool(prompts), len(calls)])
    assert len(results) == 99 and any(item[-2] and item[-1] for item in results)
    return results


if __name__ == "__main__":
    print(json.dumps(asyncio.run(replay(sys.argv[1])), ensure_ascii=False, sort_keys=True))

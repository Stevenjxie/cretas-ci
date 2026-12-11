"""Answer Blacklake yield questions from the same result the production-cost page shows.

The number comes straight from ``load_external_cost`` + ``external_cost_payload`` (the
``/external-cost`` endpoint's pair) and the same permission check. No second formula here.
"""
import unicodedata
from collections import Counter
from dataclasses import dataclass
from decimal import Decimal, ROUND_HALF_UP
from functools import partial

from common.ai_output_language import DEFAULT_AI_LOCALE
from smartbi.services import external_production

from .blacklake_ask import localized_text

SOURCE_KEY = "blacklake-yield"

# Why a work order is left out of the yield (keys come from external_production._order_yield).
_REASONS = {
    "missing_issue": ("没有领料记录", "no material issue records", "nessuna registrazione di prelievo materiali"),
    "incompatible_units": ("产出或领料单位无法换算成同一重量单位",
                           "output or issued units cannot be converted to one weight unit",
                           "unità di produzione o prelievo non convertibili in un'unica unità di peso"),
    "missing_output": ("缺少产出量", "missing output quantity", "quantità prodotta mancante"),
    "snapshot_mismatch": ("领料与工单不是同一次快照采集",
                          "material issues and the work order come from different snapshots",
                          "prelievi materiali e ordine provengono da snapshot diversi"),
    "nonpositive_input": ("领料量为 0 或负数", "non-positive issued quantity",
                          "quantità prelevata pari a zero o negativa"),
}


@dataclass(frozen=True)
class Denied:
    """The caller may not see Blacklake cost data. kind: 'role', 'scope' or 'unavailable' (check failed)."""
    kind: str


def denied_text(denied, locale=DEFAULT_AI_LOCALE):
    """Say why, with no numbers. Wording follows the permission check."""
    tr = partial(localized_text, locale)
    if denied.kind == "role":
        return tr("当前身份没有查看成本数据的权限，不能显示出成率。",
                  "Your role does not have permission to view cost data, so the production yield cannot be shown.",
                  "Il tuo ruolo non ha il permesso di vedere i dati dei costi, quindi la resa di produzione non può essere mostrata.")
    if denied.kind == "unavailable":
        return tr("暂时无法核对成本权限，请稍后重试，所以不能显示出成率。",
                  "Cost permissions cannot be verified right now. Please try again later; the production yield is not shown.",
                  "Al momento non è possibile verificare i permessi sui costi. Riprova più tardi; la resa di produzione non viene mostrata.")
    return tr("当前成本授权范围没有覆盖全部黑湖工单，不能显示出成率。",
              "Your cost access does not cover all Blacklake work orders, so the production yield cannot be shown.",
              "Il tuo accesso ai costi non copre tutti gli ordini di produzione di Blacklake, quindi la resa non può essere mostrata.")


def by_stage_text(locale=DEFAULT_AI_LOCALE):
    return localized_text(
        locale,
        "黑湖只有整张工单的出成率，没有按工序拆分的投入量，所以不能给出各工序的出成率。整体出成率可以直接问「出成率」。",
        "Blacklake only has a yield for whole work orders and no input quantities by stage, so a per-stage yield "
        "cannot be given. Ask for the production yield to get the overall figure.",
        "Blacklake ha la resa solo per ordini di produzione interi e nessuna quantità in ingresso per fase, quindi non "
        "è possibile indicare la resa per fase. Chiedi la resa di produzione per il dato complessivo.")


async def read(http_request, factory_id, start, end, *, configured_source=False):
    """The cost page's payload; Denied when the caller may not see it; None when there is no Blacklake cost source."""
    from smartbi.api.factory_production_gold import external_cost_denial

    data = await (external_production.load_external_cost(factory_id, start, end, configured_source=True)
                  if configured_source else external_production.load_external_cost(factory_id, start, end))
    if data is None:
        return None
    role = getattr(http_request.state, "role", None)
    kind, message = await external_cost_denial(http_request, factory_id, role, data)
    if message:  # Same decision as the cost page.
        return Denied(kind)
    return external_production.external_cost_payload(data)


def dataset_for(payload, collected, day):
    """One-row dataset from the SAME payload ``answer()`` reads (``summary.yieldRate``); None when no order is comparable."""
    import pandas as pd
    from .engine import Dataset

    # An empty period's cost payload carries no summary at all: that is "no comparable order", not an error.
    summary = (payload or {}).get("summary") or {}
    if not summary.get("yieldComparableOrders") or summary.get("yieldRate") is None:
        return None
    stamp = f" · 快照采集 {collected.isoformat(timespec='minutes')}" if collected else ""
    # The yield is one whole-period figure; 日期 only keeps it inside the period window the caller asked for.
    frame = pd.DataFrame([{"日期": day.isoformat(), "出成率": float(summary["yieldRate"]), "可比工单": summary["yieldComparableOrders"],
                           "工单总数": summary["workOrderCount"]}])
    return Dataset(frame, f"{SOURCE_KEY} · 黑湖全厂工单出成率{stamp}")


def build(dataset):
    """Planner candidate: one factory-wide yield point, language-neutral description, no second formula."""
    from .blacklake_cost import point_candidate
    from .metrics import Series

    row = dataset.frame.iloc[0]
    series = Series("work-order.yield", "黑湖全厂工单出成率", "生产", "%", [("全厂出成率", float(row["出成率"]))],
                    dataset.source, "nonadditive")
    candidate = point_candidate(
        series, "bar_horizontal", "全厂出成率（产出重量÷领料重量），问出成率、产出率、yield rate 时选择此项，单一汇总值",
        [f"按 {int(row['可比工单'])} 张可比工单计算（共 {int(row['工单总数'])} 张工单）；缺领料或单位无法换算的工单未计入"])
    return [candidate], []


def collected_at(payload):
    """Oldest of the two snapshots the yield is built from."""
    stamps = [payload.get(key) for key in ("costCollectedAt", "issueCollectedAt") if payload.get(key)]
    return min(stamps) if stamps else None


def names_another_product(payload, question, selected=None):
    """The question contains a product from the cost snapshot other than the one the ask flow resolved.

    Only used to hold back a figure, never to pick a product.
    """
    def normal(text):
        return unicodedata.normalize("NFKC", text).casefold()

    text = normal(question)
    own = normal(selected["label"]) if selected else ""
    words = {normal(word)
             for row in payload["products"] for word in (row["productCode"], row["productName"]) if word}
    return any(len(word) >= 2 and word in text and word not in own for word in words)


def name_product_text(locale=DEFAULT_AI_LOCALE):
    return localized_text(locale, "没有认出要看哪个产品，请写完整的产品名和编码。",
                          "The product could not be identified. Please give its full name and code.",
                          "Non è stato possibile identificare il prodotto. Indica nome completo e codice.")


def no_product_text(period, locale=DEFAULT_AI_LOCALE):
    return localized_text(
        locale, f"{period}黑湖报工里没有找到所问的产品，不能给出出成率。",
        f"{period}the product in question was not found in the Blacklake production reports, so no yield can be given.",
        f"{period}il prodotto richiesto non è presente nelle registrazioni di produzione Blacklake, "
        "quindi non è possibile indicare la resa.")


def _rate(value, locale):
    number = f"{Decimal(value).quantize(Decimal('0.1'), rounding=ROUND_HALF_UP)}"
    return (number.replace(".", ",") if locale == "it-IT" else number) + "%"


def _reasons(orders, locale):
    counts = Counter(row["yieldUnavailableReason"] for row in orders if row["yieldUnavailableReason"])
    tr = partial(localized_text, locale)
    return tr("、", ", ", ", ").join(
        tr(f"{_REASONS[key][0]} {count} 张", f"{_REASONS[key][1]}: {count}", f"{_REASONS[key][2]}: {count}")
        for key, count in sorted(counts.items(), key=lambda item: (-item[1], item[0]))
    )


def answer(payload, period, product=None, locale=DEFAULT_AI_LOCALE):
    """(text, answered): yield, comparable/total work orders, period and why orders were left out."""
    tr = partial(localized_text, locale)
    orders, scope = payload["workOrders"], payload["summary"]
    label = None
    if product:
        sku = product["sku"]
        scope = next((row for row in payload["products"] if row["productCode"] == sku), None)
        orders = [row for row in orders if row["productCode"] == sku]
        label = product["label"]
    who_zh = label or "全厂"
    who = label or tr("全厂", "factory-wide", "dell'intera fabbrica")
    lead = who + tr("", ": ", ": ") if label else ""
    total = scope["workOrderCount"] if scope else 0
    comparable = scope["yieldComparableOrders"] if scope else 0
    stop = tr("。", ".", ".")
    if not total:
        return tr(f"{period}{who_zh}在黑湖快照里没有工单，不能给出出成率。",
                  f"{period}{lead}the Blacklake snapshot has no work orders"
                  f"{'' if label else ' for the whole factory'}, so production yield cannot be given.",
                  f"{period}{lead}lo snapshot di Blacklake non contiene ordini di produzione"
                  f"{'' if label else ' per l’intera fabbrica'}, quindi non è possibile indicare la resa."), False
    reasons = _reasons(orders, locale)
    if not comparable:
        return tr(f"{period}{who_zh}有 {total} 张工单，但没有一张能算出出成率，所以不能给出出成率。原因：{reasons}。",
                  f"{period}{lead}Blacklake has {total} work order{'s' if total != 1 else ''} but none can produce "
                  f"a yield, so production yield cannot be given. Reasons: {reasons}.",
                  f"{period}{lead}Blacklake ha {total} ordin{'e' if total == 1 else 'i'} di produzione ma nessuno "
                  f"consente di calcolare la resa. Motivi: {reasons}."), False
    rate = _rate(scope["yieldRate"], locale)
    en_orders = lambda n: f"{n} work order{'s' if n != 1 else ''}"
    text = tr(f"{period}{who_zh}出成率为 {rate}，按 {comparable} 张可比工单计算（共 {total} 张工单）。"
              "算法：可比工单的产出重量÷领料重量。",
              f"{period}{who + ' ' if not label else lead}production yield was {rate}, from {comparable} comparable "
              f"{en_orders(comparable)[len(str(comparable)) + 1:]} out of {total} (output weight divided by issued "
              "material weight).",
              f"{period}{lead}la resa di produzione{'' if label else ' ' + who} è {rate}, calcolata su {comparable} "
              f"ordin{'e confrontabile' if comparable == 1 else 'i confrontabili'} (ordini totali: {total}; peso prodotto diviso "
              "peso del materiale prelevato).")
    left = total - comparable
    if not left:
        return text, True
    return text + tr("", " ", " ") + tr(
        f"另有 {left} 张工单没有进入计算：{reasons}{stop}",
        f"{en_orders(left)} {'was' if left == 1 else 'were'} left out: {reasons}{stop}",
        f"{left} ordin{'e è stato escluso' if left == 1 else 'i sono stati esclusi'} dal calcolo: {reasons}{stop}"), True

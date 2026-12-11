"""Short en/it alias text for Blacklake candidates (B130-R4).

The planner shortlist (planner_catalog) scores question terms against the
catalogue ``metric`` text, which is Chinese-only for Blacklake. Italian words
therefore score 0 and the cut fell back to catalogue order. These aliases are
plain descriptive text appended to ``aiMetric``; they are not routing rules.
"""

ALIASES = {
    "process.good": "good quantity by process, e.g. slicing, packing / "
                    "produzione conforme (buona) per processo, es. taglio, confezionamento",
    "process.defects": "defects by process / non conforme, difetti per processo",
    "process.defect_rate": "defect rate by process / tasso di difettosità per processo, non conforme",
    "finished.good": "finished goods receipt good quantity per day / "
                     "quantità conforme (buona) giornaliera in ingresso prodotto finito",
    "finished.defects": "finished goods receipt defects per day / "
                        "difetti non conforme giornalieri in ingresso prodotto finito",
    "finished.defect_rate": "finished goods receipt defect rate trend / "
                            "tasso di difettosità giornaliero prodotto finito, non conforme",
    "finished.defect_rate.total": "finished goods receipt overall defect rate / "
                                  "tasso di difettosità complessivo prodotto finito, non conforme",
    "finished.ranking": "finished goods receipt good quantity ranking by product / "
                        "classifica per prodotto finito, quantità conforme",
    "finished.good_rate.ranking": "product good rate ranking, pass rate / "
                                  "classifica tasso di conformità per prodotto finito",
    "work-order-total.total": "work order total cost / costo totale ordini di produzione",
    "work-order-material.total": "work order material cost / costo materiali ordini di produzione",
    "work-order-labor.total": "work order labor cost / costo manodopera ordini di produzione",
    "work-order-total.trend": "daily work order cost trend / andamento giornaliero costo ordini di produzione",
    "work-order-total.product": "work order cost by product / costo ordini di produzione per prodotto",
    "work-order.count": "number of work orders / numero di ordini di produzione",
    "work-order.unit-cost": "work order unit cost / costo unitario ordini di produzione",
    "work-order-output.ranking": "work order production quantity ranking / classifica quantità prodotta per ordine",
    "work-order-output.total": "work order production quantity total / quantità prodotta totale ordini",
    "work-order.yield": "yield rate / resa di produzione, rendimento",
    "material-issue.amount.ranking": "material issue amount ranking by material / "
                                     "classifica importo materiali prelevati per materiale",
}


def with_alias(candidate, key):
    """Append the en/it alias for ``key`` to ``candidate['aiMetric']`` (idempotent)."""
    prefix = str(key).split("@", 1)[0]
    alias = ALIASES.get(prefix)
    if alias:
        base = candidate.get("aiMetric") or prefix
        if alias not in base:
            candidate["aiMetric"] = f"{base} / {alias}"
    return candidate

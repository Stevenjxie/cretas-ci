"""English and Italian rule-generated chart prose from the original series."""
from __future__ import annotations

import math


METRICS = {
    "en-US": {"cost": "cost", "quantity": "quantity", "count": "count", "revenue": "revenue",
              "pct": "share", "margin": "profit", "profit": "profit"},
    "it-IT": {"cost": "il costo", "quantity": "la quantità", "count": "la quantità", "revenue": "il fatturato",
              "pct": "la quota", "margin": "l'utile", "profit": "l'utile"},
}

TEXT = {
    "en-US": {
        "item": "item {index}",
        "same": "The {metric} is the same in all {count} records.",
        "extremes": "The highest {metric} was for {high} and the lowest was for {low}.",
        "change": " From {first} to {last}, the {metric} {direction} by {percent}.",
        "increased": "increased",
        "decreased": "decreased",
        "share": " {high} accounted for {percent} of the total shown.",
        "zero": " The first record is zero, so a relative change cannot be calculated.",
        "days": "Check a wider date range to see whether the pattern holds.",
        "products": "Check the product records and compare them over the same period.",
        "cost": "Compare the work orders for {high} and {low} to see whether order volume, material costs or labor costs explain the gap.",
        "quantity": "Check the production records for {low} for missing production steps and compare the units used.",
        "general": "Compare the records for {high} and {low} to find what accounts for the gap.",
    },
    "it-IT": {
        "item": "voce {index}",
        "same": "Per {metric}, tutte le {count} registrazioni hanno lo stesso valore.",
        "extremes": "Il massimo per {metric} si registra per {high}, il minimo per {low}.",
        "change": " Da {first} a {last}, {metric} {direction} del {percent}.",
        "increased": "ha registrato un aumento",
        "decreased": "ha registrato un calo",
        "share": " {high} rappresenta il {percent} del totale mostrato.",
        "zero": " Il primo valore è zero, quindi non si può calcolare la variazione percentuale.",
        "days": "Controlla un periodo più ampio per capire se l'andamento si ripete.",
        "products": "Controlla i dati dei prodotti confrontandoli nello stesso periodo.",
        "cost": "Confronta gli ordini di produzione per {high} e {low} per capire se la differenza dipende dal numero di ordini, dai materiali o dalla manodopera.",
        "quantity": "Controlla le registrazioni della produzione per {low}, verifica se manca qualche fase di produzione e confronta le unità usate.",
        "general": "Confronta i dati di {high} e {low} per capire da dove nasce la differenza.",
    },
}


def chart_rules(ctx, labels: list[str]) -> tuple[str, str] | None:
    values = ctx.series_values
    if len(values) < 2 or not all(math.isfinite(value) for value in values):
        return None
    text = TEXT[ctx.locale]
    metric = METRICS[ctx.locale].get(ctx.y_metric, "value" if ctx.locale == "en-US" else "l'indicatore")
    labels = [labels[i] if i < len(labels) and labels[i] else text["item"].format(index=i + 1)
              for i in range(len(values))]
    high_index = max(range(len(values)), key=values.__getitem__)
    low_index = min(range(len(values)), key=values.__getitem__)
    high, low = values[high_index], values[low_index]
    is_time = ctx.x_dim == "time"
    if high == low:
        return (text["same"].format(metric=metric, count=len(values)),
                text["days" if is_time else "products"])

    def percentage(value):
        formatted = f"{value:.1f}%"
        return formatted.replace(".", ",") if ctx.locale == "it-IT" else formatted

    fields = {"metric": metric, "high": labels[high_index], "low": labels[low_index]}
    finding = text["extremes"].format(**fields)
    if is_time:
        first, last = values[0], values[-1]
        if first == 0:
            finding += text["zero"]
        else:
            change = (last - first) / abs(first) * 100
            if math.isfinite(change) and round(abs(change), 1):
                finding += text["change"].format(
                    metric=metric, first=labels[0], last=labels[-1],
                    direction=text["increased" if change > 0 else "decreased"],
                    percent=percentage(abs(change)),
                )
    elif ctx.aggregation == "sum" and low >= 0 and math.isfinite(sum(values)):
        finding += text["share"].format(high=fields["high"], percent=percentage(100 * (high / sum(values))))
    next_step = ctx.y_metric if ctx.y_metric in {"cost", "quantity"} else "general"
    return finding, text[next_step].format(**fields)

"""The visible rule conclusions, shared by Excel, PPT and PDF exports."""
from typing import Any, Dict, List, Mapping, Optional

from common.locale import DEFAULT_LANGUAGE
from smartbi.services.financial.ppt_locale import PPT_TEXT


def conclusion_rows(headline: Optional[Dict[str, Any]],
                    findings: Optional[Dict[str, List[str]]], *,
                    labels: Mapping = PPT_TEXT[DEFAULT_LANGUAGE]) -> List[List[str]]:
    rows: List[List[str]] = []
    text = (headline or {}).get("text")
    if text and str(text).strip():
        rows.append([labels["headline"], str(text)])
    for key in ("good", "attention", "suggestions"):
        for line in (findings or {}).get(key) or []:
            if str(line).strip():
                rows.append([labels[key], str(line)])
    return rows

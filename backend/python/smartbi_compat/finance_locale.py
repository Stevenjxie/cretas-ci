"""Request-language wording for fixed SmartBI finance and production report texts.

Mirrors the Java ``finance-report`` catalog (``i18n/finance-report_<locale>.properties``): zh-CN is the
original text byte for byte, other locales are added next to it. The language is the highest-weight
supported ``Accept-Language`` of the request (the same contract as ``common.locale``).
"""
from __future__ import annotations

from contextvars import ContextVar
from typing import Optional

from common.locale import ACCEPT_LANGUAGE, DEFAULT_LANGUAGE, resolve_locale

_TEXTS: dict[str, dict[str, str]] = {
    "zh-CN": {
        "AR_LEDGER": "当前往来台账，不随所选月份变化",
        "AR_UPLOAD": "上传应收减回款，结束日往前一年（{0} 至 {1}），最近批次 {2}",
        "AR_EMPTY": "暂无数据",
        "AR_UNAVAILABLE": "暂不可用",
        "AR_SECTION": "上传数据",
        "AR_AP_DENIED": "没有查看往来金额的权限",
        "GROSS_PROFIT": "销售收入减去销售成本",
        "GROSS_MARGIN": "毛利额占销售收入的比例",
        "NET_PROFIT": "毛利减去各项费用后的利润",
        "NET_MARGIN": "净利润占销售收入的比例",
        "ROI": "毛利额与成本的比率",
        "MISSING": "所选期间缺少收入或成本数据，无法计算",
        "EMPTY_PERIOD": "所选期间暂无数据",
        "MISSING_NET": "所选期间缺少净利润数据，无法计算",
        "GROSS_PROFIT_NAME": "毛利额",
        "GROSS_MARGIN_NAME": "毛利率",
        "NET_PROFIT_NAME": "净利润",
        "NET_MARGIN_NAME": "净利率",
        "ROI_NAME": "投入产出比",
        "PROFIT_TREND": "利润趋势分析",
        "COST_STRUCTURE": "成本结构分析",
        "RECEIVABLE_AGING": "应收账款账龄分布",
        "AMOUNT": "金额",
        "GROSS_MARGIN_AXIS": "毛利率(%)",
        "OPERATING_REVENUE": "营业收入",
        "OPERATING_COST": "营业成本",
        "NO_PRODUCTION_DATA": "暂无生产数据",
        "RECEIVABLE_BALANCE_NAME": "应收余额",
        "RECEIVABLE_BALANCE_DESC": "尚未收回的应收账款总额",
        "COLLECTION_RATE_NAME": "回款率",
        "COLLECTION_RATE_DESC": "已回款金额占应收总额的比例",
        "AGING_30_RATIO_NAME": "30天以上账龄占比",
        "AGING_30_RATIO_DESC": "账龄超过30天的应收款占比",
        "AGING_60_RATIO_NAME": "60天以上账龄占比",
        "AGING_60_RATIO_DESC": "账龄超过60天的应收款占比",
        "AGING_90_RATIO_NAME": "90天以上账龄占比",
        "AGING_90_RATIO_DESC": "账龄超过90天的高风险应收款占比",
        "PAYABLE_BALANCE_NAME": "应付余额",
        "PAYABLE_BALANCE_DESC": "尚未支付的应付账款总额",
        "PAYABLE_DAYS_NAME": "应付周转天数",
        "PAYABLE_DAYS_DESC": "平均付款周期",
        "BUDGET_EXECUTION_NAME": "预算执行率",
        "BUDGET_EXECUTION_DESC": "实际支出占预算的比例",
        "BUDGET_VARIANCE_NAME": "预算差异",
        "BUDGET_VARIANCE_DESC": "实际支出与预算的差额",
        "BUDGET_VARIANCE_RATE_NAME": "预算偏差率",
        "BUDGET_VARIANCE_RATE_DESC": "预算差异占预算的比例",
        "BUDGET_REMAINING_NAME": "预算剩余",
        "BUDGET_REMAINING_DESC": "剩余可用预算额度",
    },
    "en-US": {
        "AR_LEDGER": "Current ledger, independent of the selected month",
        "AR_UPLOAD": "Uploaded receivables less collections, one year ending on the end date ({0} to {1}), latest batch {2}",
        "AR_EMPTY": "No data",
        "AR_UNAVAILABLE": "Temporarily unavailable",
        "AR_SECTION": "Uploaded data",
        "AR_AP_DENIED": "You do not have permission to view receivable, payable, or advance balances.",
        "GROSS_PROFIT": "Sales revenue minus cost of sales",
        "GROSS_MARGIN": "Gross profit as a share of sales revenue",
        "NET_PROFIT": "Profit after expenses are deducted from gross profit",
        "NET_MARGIN": "Net profit as a share of sales revenue",
        "ROI": "Ratio of gross profit to cost",
        "MISSING": "Revenue or cost data is missing for the selected period, so this cannot be calculated",
        "EMPTY_PERIOD": "No data for the selected period",
        "MISSING_NET": "Net profit data is missing for the selected period",
        "GROSS_PROFIT_NAME": "Gross profit",
        "GROSS_MARGIN_NAME": "Gross margin",
        "NET_PROFIT_NAME": "Net profit",
        "NET_MARGIN_NAME": "Net margin",
        "ROI_NAME": "Input-output ratio",
        "PROFIT_TREND": "Profit trend analysis",
        "COST_STRUCTURE": "Cost structure analysis",
        "RECEIVABLE_AGING": "Accounts receivable aging distribution",
        "AMOUNT": "Amount",
        "GROSS_MARGIN_AXIS": "Gross margin (%)",
        "OPERATING_REVENUE": "Operating revenue",
        "OPERATING_COST": "Operating cost",
        "NO_PRODUCTION_DATA": "No production data yet",
        "RECEIVABLE_BALANCE_NAME": "Receivables balance",
        "RECEIVABLE_BALANCE_DESC": "Total outstanding receivables",
        "COLLECTION_RATE_NAME": "Collection rate",
        "COLLECTION_RATE_DESC": "Amount collected as a share of total receivables",
        "AGING_30_RATIO_NAME": "Share older than 30 days",
        "AGING_30_RATIO_DESC": "Share of receivables older than 30 days",
        "AGING_60_RATIO_NAME": "Share older than 60 days",
        "AGING_60_RATIO_DESC": "Share of receivables older than 60 days",
        "AGING_90_RATIO_NAME": "Share older than 90 days",
        "AGING_90_RATIO_DESC": "Share of high-risk receivables older than 90 days",
        "PAYABLE_BALANCE_NAME": "Payables balance",
        "PAYABLE_BALANCE_DESC": "Total outstanding payables",
        "PAYABLE_DAYS_NAME": "Days payable outstanding",
        "PAYABLE_DAYS_DESC": "Average payment cycle",
        "BUDGET_EXECUTION_NAME": "Budget utilization rate",
        "BUDGET_EXECUTION_DESC": "Actual spending as a share of budget",
        "BUDGET_VARIANCE_NAME": "Budget variance",
        "BUDGET_VARIANCE_DESC": "Difference between actual spending and budget",
        "BUDGET_VARIANCE_RATE_NAME": "Budget variance rate",
        "BUDGET_VARIANCE_RATE_DESC": "Budget variance as a share of budget",
        "BUDGET_REMAINING_NAME": "Remaining budget",
        "BUDGET_REMAINING_DESC": "Remaining available budget",
    },
    "it-IT": {
        "AR_LEDGER": "Saldo contabile attuale, indipendente dal mese selezionato",
        "AR_UPLOAD": "Crediti caricati meno incassi, anno fino alla data finale ({0} – {1}), ultimo lotto {2}",
        "AR_EMPTY": "Nessun dato",
        "AR_UNAVAILABLE": "Temporaneamente non disponibile",
        "AR_SECTION": "Dati caricati",
        "AR_AP_DENIED": "Non hai il permesso di visualizzare gli importi di crediti, debiti o anticipi.",
        "GROSS_PROFIT": "Ricavi di vendita meno costo del venduto",
        "GROSS_MARGIN": "Margine lordo in percentuale dei ricavi di vendita",
        "NET_PROFIT": "Utile dopo la detrazione delle spese dal margine lordo",
        "NET_MARGIN": "Utile netto in percentuale dei ricavi di vendita",
        "ROI": "Rapporto tra margine lordo e costo",
        "MISSING": "Nel periodo selezionato mancano i dati di ricavi o costi, quindi non è possibile calcolarlo",
        "EMPTY_PERIOD": "Nessun dato per il periodo selezionato",
        "MISSING_NET": "Mancano i dati sull'utile netto per il periodo selezionato",
        "GROSS_PROFIT_NAME": "Utile lordo",
        "GROSS_MARGIN_NAME": "Margine lordo",
        "NET_PROFIT_NAME": "Utile netto",
        "NET_MARGIN_NAME": "Margine netto",
        "ROI_NAME": "Rapporto tra utile lordo e costi",
        "PROFIT_TREND": "Analisi dell'andamento degli utili",
        "COST_STRUCTURE": "Analisi della struttura dei costi",
        "RECEIVABLE_AGING": "Distribuzione dei crediti per anzianità",
        "AMOUNT": "Importo",
        "GROSS_MARGIN_AXIS": "Margine lordo (%)",
        "OPERATING_REVENUE": "Ricavi operativi",
        "OPERATING_COST": "Costi operativi",
        "NO_PRODUCTION_DATA": "Nessun dato di produzione disponibile",
        "RECEIVABLE_BALANCE_NAME": "Saldo dei crediti",
        "RECEIVABLE_BALANCE_DESC": "Totale dei crediti ancora da incassare",
        "COLLECTION_RATE_NAME": "Tasso di incasso",
        "COLLECTION_RATE_DESC": "Quota dell'importo incassato sul totale dei crediti",
        "AGING_30_RATIO_NAME": "Quota oltre 30 giorni",
        "AGING_30_RATIO_DESC": "Quota dei crediti con anzianità superiore a 30 giorni",
        "AGING_60_RATIO_NAME": "Quota oltre 60 giorni",
        "AGING_60_RATIO_DESC": "Quota dei crediti con anzianità superiore a 60 giorni",
        "AGING_90_RATIO_NAME": "Quota oltre 90 giorni",
        "AGING_90_RATIO_DESC": "Quota dei crediti ad alto rischio con anzianità superiore a 90 giorni",
        "PAYABLE_BALANCE_NAME": "Saldo dei debiti",
        "PAYABLE_BALANCE_DESC": "Totale dei debiti ancora da pagare",
        "PAYABLE_DAYS_NAME": "Giorni medi di pagamento",
        "PAYABLE_DAYS_DESC": "Tempo medio di pagamento",
        "BUDGET_EXECUTION_NAME": "Tasso di utilizzo del budget",
        "BUDGET_EXECUTION_DESC": "Quota del budget effettivamente spesa",
        "BUDGET_VARIANCE_NAME": "Scostamento dal budget",
        "BUDGET_VARIANCE_DESC": "Differenza tra spesa effettiva e budget",
        "BUDGET_VARIANCE_RATE_NAME": "Scostamento percentuale dal budget",
        "BUDGET_VARIANCE_RATE_DESC": "Scostamento in percentuale del budget",
        "BUDGET_REMAINING_NAME": "Budget residuo",
        "BUDGET_REMAINING_DESC": "Budget ancora disponibile",
    },
}

_LANGUAGE: ContextVar[str] = ContextVar("finance_report_language", default=DEFAULT_LANGUAGE)


def request_language(request) -> str:
    return resolve_locale(getattr(request, "headers", {}).get(ACCEPT_LANGUAGE))


def bind_request_language(request) -> str:
    """Remember the request's language for the rest of this request's task."""
    language = request_language(request)
    _LANGUAGE.set(language)
    return language


def current_language() -> str:
    return _LANGUAGE.get()


def say(key: str, language: Optional[str] = None) -> str:
    table = _TEXTS.get(language or _LANGUAGE.get()) or _TEXTS[DEFAULT_LANGUAGE]
    return table.get(key) or _TEXTS[DEFAULT_LANGUAGE][key]

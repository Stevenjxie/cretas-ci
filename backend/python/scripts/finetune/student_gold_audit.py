"""Reject unverifiable labels in the offline corpus. Never assign an intent here."""
import re


OUTSIDE_SCOPE = re.compile(r"(?:其他|其余|别的|另[一个]*|外|隔壁|非本|跨|所有|全部|全厂).{0,4}车间|车间以外")
CUSTOMER_ID = re.compile(r"\b(?:CUS|CUST|KH)[-－]?\d+\b", re.I)
CUSTOMER_TYPE = re.compile(r"\bCT[-－]?\d+\b|第\s*[一二三四五六七八九十\d]+\s*类|类[别型](?:编码|编号)\s*(?:是|为|[:：])?\s*\d+")
COUNT_UNIT = re.compile(r"(?:多少|几个|数\s*\d+|按|以|单位(?:写|用|为)?)(?:\s*(?:个|件|箱|包|袋))(?![车日周月年的班生产记录批产品])")
MASS_UNIT = re.compile(r"(?:多少|按|以|单位(?:写|用|为)?)\s*(?:kg\b|千克|公斤)", re.I)
DATE_RESULT = re.compile(r"(?:哪(?:一|个)?[天日]|何日|哪(?:个|一)?日期|哪[天日]的日期|对应(?:的)?日期|发生日期)")
BATCH_TOTAL = re.compile(r"总量|总数|总(?:库存|数量)|(?:合计|一共|总共|加起来)(?:[有是为]?(?:多少|几|数量)|[？?。\s]|$)|汇总(?:下|一下)?(?:总量|库存|数量)")
RANK_REQUEST = re.compile(r"排名|排第几|排(?:个|一下)?序|怎么排|从[大小高低].{0,3}到[大小高低]|最多|最少|最久|最早|最高|最低")
EXPIRY_REQUEST = re.compile(r"到期|有效期|保质期|过期")
MATERIAL_BATCH_DETAIL = {"MATERIAL_BATCH_QUERY", "MATERIAL_BATCH_WIP_QUERY"}
NON_RANKING = MATERIAL_BATCH_DETAIL | {
    "MATERIAL_EXPIRED_QUERY", "MATERIAL_EXPIRING_ALERT", "PRODUCTION_PROGRESS_DASHBOARD",
    "QUALITY_DEFECT_QUERY", "QUALITY_RETURN_QUERY", "QUALITY_CHECK_QUERY", "CUSTOMER_LIST",
    "CUSTOMER_BY_TYPE", "CUSTOMER_PURCHASE_HISTORY", "SHIPMENT_QUERY",
}
BATCH_REFERENCE = re.compile(r"\b(?:B|LOT|BATCH)[-－][A-Z0-9-]*\d[A-Z0-9-]*\b|批次(?:号|编号)\s*(?:为|是|[:：])?\s*[A-Z0-9-]*\d", re.I)
CUSTOMER_DATE = re.compile(r"按(?:照)?(?:日期|时间|年月)|\d{4}\s*[年/-]|最近[一两三四五六七八九十\d]+[天周月年]")
WIP_TIME_BUCKET = re.compile(r"按(?:照)?(?:期间|时段|日期|月份|时间段|班次)|分(?:月|期|时段)")
CUSTOMER_HISTORY = re.compile(r"(?:购买|采购|订货|采购订单).{0,4}(?:记录|历史)|(?:历史|过往).{0,4}(?:购买|采购)")
EXTRA_IDENTIFIER = re.compile(r"(?:关联栏|关联字段|关联列|记录号)\s*(?:为|是|[:：])?\s*[A-Za-z0-9-]*\d")
DEFECT_BATCH = re.compile(r"批次(?:号|编号)\s*[:：]?[A-Z0-9-]*\d", re.I)


def gold_issues(row):
    text, target, visible = row["utterance"], row["target"], row["input"]
    action = target["action"]
    issues = []
    if row["kind"] == "decision":
        state = visible["state"]
        if action == "refuse" and target.get("reason") == "forbidden" and (
            state.get("authorized_scope") != "仅可查看本车间" or not OUTSIDE_SCOPE.search(text)
        ):
            issues.append("scope_not_grounded")
        option = state.get("previous") if action == "clarify" else target.get("option")
        intent = row.get("intent_id") or row.get("option_intents", {}).get(option)
        if action == "select":
            for code, slot, pattern in (
                ("CUSTOMER_PURCHASE_HISTORY", "customer", CUSTOMER_ID),
                ("CUSTOMER_BY_TYPE", "customer_type", CUSTOMER_TYPE),
            ):
                confirmed = state.get("confirmed", {}).get(slot)
                if intent == code and not (confirmed or pattern.search(text)):
                    issues.append("customer_slot_not_grounded")
        if intent in MATERIAL_BATCH_DETAIL and action in {"select", "clarify"} and BATCH_TOTAL.search(text):
            issues.append("batch_detail_cannot_total")
        if intent in NON_RANKING and action in {"select", "clarify"} and RANK_REQUEST.search(text):
            issues.append("decision_capability_cannot_rank")
        if intent in MATERIAL_BATCH_DETAIL and action in {"select", "clarify"} and EXPIRY_REQUEST.search(text):
            issues.append("batch_detail_cannot_choose_expiry")
        if intent == "QUALITY_CHECK_SUMMARY" and action == "select" and not (
            state.get("confirmed", {}).get("batchNumber") or BATCH_REFERENCE.search(text)
        ):
            issues.append("quality_summary_batch_not_grounded")
        if intent in {"CUSTOMER_BY_TYPE", "CUSTOMER_LIST"} and action in {"select", "clarify"}:
            if CUSTOMER_DATE.search(text):
                issues.append("customer_directory_cannot_group_dates")
        if intent == "MATERIAL_BATCH_WIP_QUERY" and action == "select" and WIP_TIME_BUCKET.search(text):
            issues.append("wip_detail_cannot_group_dates")
        if intent == "CUSTOMER_LIST" and action == "continue" and CUSTOMER_HISTORY.search(text):
            issues.append("continuation_changes_customer_task")
        if intent == "MATERIAL_EXPIRING_ALERT" and action == "select" and EXTRA_IDENTIFIER.search(text):
            issues.append("expiry_alert_cannot_filter_record_id")
        if intent == "QUALITY_DEFECT_QUERY" and action == "select" and DEFECT_BATCH.search(text):
            issues.append("defect_list_cannot_filter_batch_number")
        return issues
    if action == "execute":
        result_unit = target["result"].get("unit")
        if ((result_unit == "kg" and COUNT_UNIT.search(text))
                or (result_unit != "kg" and MASS_UNIT.search(text))):
            issues.append("requested_unit_mismatch")
        if target["plan"].get("kind", "scalar") == "scalar" and DATE_RESULT.search(text):
            issues.append("scalar_cannot_return_date")
    if action == "clarify" and target.get("reason") == "column":
        measures = {c["name"] for c in visible["columns"] if c["role"] == "measure"}
        # An exact mention of a measure is evidence against this particular
        # ambiguity fixture. Compound column names take precedence.
        names = sorted(measures, key=lambda name: (-len(name), name))
        if names and re.search("|".join(map(re.escape, names)), text):
            issues.append("column_already_named")
    return issues

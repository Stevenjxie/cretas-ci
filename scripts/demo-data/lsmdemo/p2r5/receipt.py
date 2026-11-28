"""Append the P2R5 evidence to the existing private P2 receipt."""

import argparse
import hashlib
import json
import os
import subprocess
from datetime import datetime, timezone
from pathlib import Path


def read(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def git(*args):
    return subprocess.check_output(("git", *args), text=True, encoding="utf-8").strip()


def make_receipt(root, args):
    work = root / "p2r5"
    before, after = (read(work / f"api-{tag}.json") for tag in ("before", "after"))
    before_fields, after_fields = (read(work / f"display-{tag}-counts.json") for tag in ("before", "after"))
    commit_checks = read(work / "display-commit.json")
    fact_snapshots = {tag: [row for row in read(work / f"smartbi-{tag}.json") if row["kind"] == "smartbi_baseline"]
                      for tag in ("before", "after")}
    runtime = work / "python-runtime.log"
    etl = read(work / "etl.json")
    audit = read(work / "audit.json")
    scope_reasons = {
        "finished_goods_adjustment_log.reason": "旧报损/处置审计记录",
        "quality_check_items.item_name": "质检标准配置项，验收卡未指向该配置",
        "work_processes.process_name": "报工和配方等入口可按名称查找工序，属于自然键",
    }
    surveys = {
        tag: {f"{row['table']}.{row['column']}": row["live"] for row in read(work / file)
              if row["kind"] == "text_hits"}
        for tag, file in (("before", "survey.json"), ("after", "survey-after.json"))
    }
    assert etl["status"] == "confirmed" and etl["job_id"] in runtime.read_text(encoding="utf-8-sig")
    assert before_fields.keys() == after_fields.keys() and sum(after_fields.values()) == 0
    assert after["price_trend_materials"]["display_hits"] == 0
    assert after["label_counts"]["readback"]["counts"]["NEEDS_REVIEW"] == 2
    assert after["label_counts"]["readback"]["counts"]["REVIEWED"] == 2
    assert audit["all_other_counts_unchanged"] and audit["llm"]["count"] == 0
    assert audit["operation_and_notify"]["notification_rows"] == 0
    recall_ids = [row["id"] for row in before["recalls"]["readback"] if row["status"] == "COMPLETED"]
    assert len(recall_ids) == 2

    return {
        "id": "LSMDEMO-DATA-1128-P2R5",
        "status": "blocked",
        "completed_scoped_data": True,
        "worktree": str(Path.cwd()),
        "branch": git("branch", "--show-current"),
        "base_sha": git("rev-parse", args.base),
        "commit": git("rev-parse", "HEAD"),
        "changed_files": git("diff", "--name-only", args.base, "HEAD").splitlines(),
        "pr": args.pr,
        "pr_url": f"https://github.com/cretasfuture-ai/cretas/pull/{args.pr}",
        "recorded_at": datetime.now(timezone.utc).isoformat(),
        "tenant_proof": {**read(work / "tenant.json"), "unified_login_and_me_verified": True},
        "display_text": {
            "reason": "存量单据及台账将名称另存为展示快照；部分主数据和显示备注也带旧字样。",
            "before_after_by_column": {
                field: {"before": count, "after": after_fields[field]} for field, count in before_fields.items()
            },
            "affected_rows": sum(row.get("rows", 0) for row in commit_checks),
            "affected_tables": sum("table" in row for row in commit_checks),
            "protected_fields": "金额、数量、状态、编号、关联 ID、created_at 及一切未授权字段逐行摘要相同。",
            "timestamp_trigger_rows": sum(row.get("trigger_timestamps", 0) for row in commit_checks),
            "before_values_backup": str(work / "display-backup.json"),
            "backup_sha256": hashlib.sha256((work / "display-backup.json").read_bytes()).hexdigest(),
            "transaction_readback": str(work / "display-commit.json"),
            "cache": read(work / "material-cache.json"),
            "outside_scope_display_survey": {
                **{key: {"before": surveys["before"].get(key, 0), "after": surveys["after"].get(key, 0),
                         "reason": reason} for key, reason in scope_reasons.items()},
                "soft_deleted_rows_and_batch_identifiers": "保留原记录与批号。",
                "evidence": str(work / "survey-after.json"),
            },
        },
        "label_qc": {
            "reason": "页面读取 label_qc_tasks 和 label_qc_photos。已有 665 条 labels 是编码标签。",
            "before": before["label_counts"]["readback"]["counts"],
            "after": after["label_counts"]["readback"]["counts"],
            "sample_ids": read(work / "label-readback.json"),
            "before_backup": str(work / "label-before.json"),
            "writes": {
                "api": ["label_qc_tasks", "label_qc_photos", "attachments", "label_qc_annotations"],
                "sql": {"label_qc_tasks": ["status", "version", "updated_at"]},
                "scope": "使用本租户既有成品批次。样张经产品附件 API，回读原图 SHA-256 后才开始人工审核。",
            },
            "screening_blocker": "QUEUED/ANALYZING 会由后台自动派发或恢复。真实接入图片后会触发视觉分析，卡要求零 LLM。",
        },
        "recalls": {
            "before": [before[f"recall_{code}"]["readback"] for code in recall_ids],
            "after": [after[f"recall_{code}"]["readback"] for code in recall_ids],
            "write_rows": 0,
            "reason": "两起均有原成品与已冻结发运范围。每起有 1 个可能的调拨单，后端返回 PARTIAL 并附成品；"
                      "列表只处理 MATCHED，PARTIAL 且 reason 为 null 时显示“没查到成品追溯结果”。",
        },
        "attendance": {
            "before": before["attendance"]["readback"], "after": after["attendance"]["readback"], "write_rows": 0,
            "reason": "528 条 = 515 正常 + 6 迟到 + 7 早退。页面把“迟到/早退”卡只赋值为 lateCount，遗漏 earlyLeaveCount。",
            "db_evidence": str(work / "diagnose.json"),
        },
        "smartbi": {
            "capability": {"before": before["smartbi_capability"], "after": after["smartbi_capability"],
                           "reason": "Python 加载进程级 CAPABILITY_ROLLOUT_FACTORIES 时未纳入 LSMDEMO。"
                                     "同一日志 F006、LIUSHANMEN 为 200，FOOD_0000_001 为 503。"
                                     "没有可补的租户配置行，改名单需要允许修改服务运行配置。"},
            "regional_dashboard": {
                "before": before["dashboard"], "after": after["dashboard"], "write_rows": 0,
                "reason": "地区组件只消费 executive 的 region 排行。Gold 无销售来源时，系统订单兜底只提供 KPI。"
                          "现有客户主表无区域列，增加客户地址也不进入此排行。",
            },
            "runtime_read_only_evidence": str(runtime),
        },
        "etl": {**etl, "fact_snapshot": fact_snapshots},
        "api_readback": after,
        "scope_and_side_effects": audit,
        "pending_product_items": [
            "包装标签的真实 AI 初筛需要模型调用，本批保持零调用。",
            "召回列表需按 PARTIAL 成品及调拨警示显示。",
            "考勤汇总需纳入早退。",
            "SmartBI 能力灰度配置与地区排行数据源仍待处理。",
        ],
        "verification": {
            "final_readback": str(work / "final-readback.log"),
            "sql_and_python_checks": str(work / "local-validation.log"),
            "evidence_directory": str(work),
            "merged": False,
            "deployed": False,
        },
    }


def append(path, section):
    original = path.read_bytes()
    source = original.decode("utf-8-sig")
    existing = json.loads(source)
    if "p2r5" in existing:
        raise RuntimeError("Receipt already contains p2r5")
    end = source.rfind("}")
    content = json.dumps({"p2r5": section}, ensure_ascii=False, indent=2)
    updated = source[:end].rstrip() + ",\n" + content[2:] + source[end + 1:]
    assert json.loads(updated) == {**existing, "p2r5": section}
    payload = updated.encode("utf-8")
    if original.startswith(b"\xef\xbb\xbf"):
        payload = b"\xef\xbb\xbf" + payload
    pending = path.with_suffix(".p2r5.tmp")
    with pending.open("xb") as handle:
        handle.write(payload)
        handle.flush()
        os.fsync(handle.fileno())
    if path.read_bytes() != original:
        pending.unlink()
        raise RuntimeError("Receipt changed concurrently")
    pending.replace(path)
    assert read(path) == {**existing, "p2r5": section}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--work", type=Path, required=True)
    parser.add_argument("--base", required=True)
    parser.add_argument("--pr", type=int, required=True)
    args = parser.parse_args()
    if git("branch", "--show-current") != "codex/lsmdemo-data-1128-p2r5" or git("status", "--porcelain"):
        raise RuntimeError("Receipt requires the clean P2R5 branch")
    section = make_receipt(args.work, args)
    append(args.work / "RECEIPT-P2.json", section)
    print(f"p2r5 appended and verified. PR #{args.pr}.")


if __name__ == "__main__":
    main()

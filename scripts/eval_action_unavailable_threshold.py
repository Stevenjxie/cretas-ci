"""Score saved choice distributions against labeled intent/mode rows.

Inputs are JSONL decision calls, the candidate mode catalog JSON, and gold
JSONL. The call file must contain id, gold and probs; this script never calls a
model or opens a production connection.
"""
import argparse
import json
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / "backend" / "python"))
from ai.db import _is_write_row  # noqa: E402


def jsonl(path):
    return [json.loads(line) for line in pathlib.Path(path).read_text(encoding="utf-8").splitlines() if line.strip()]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--calls", nargs="+", required=True)
    parser.add_argument("--catalog", required=True)
    parser.add_argument("--gold", required=True)
    args = parser.parse_args()
    catalog = json.loads(pathlib.Path(args.catalog).read_text(encoding="utf-8"))
    by_code = {r["intent_code"]: r for r in catalog if r["factory_id"] is None}
    by_code.update({r["intent_code"]: r for r in catalog if r["factory_id"] == "F006"})
    gold = {r["id"]: r for r in jsonl(args.gold)}
    calls = [r for path in args.calls for r in jsonl(path)]
    selected = []
    for row in calls:
        probs = row.get("probs") or {}
        if not probs:
            continue
        p = max(probs.values())
        winners = [code for code, score in probs.items() if score == p]
        if len(winners) != 1 or winners[0] not in by_code or _is_write_row(by_code[winners[0]]):
            continue
        label = gold[row["id"]]
        selected.append((p, winners[0] == label["intent"] and label["mode"] == "READ"))
    print(f"calls={len(calls)} selected_read={len(selected)}")
    for percent in range(50, 100, 5):
        items = [correct for p, correct in selected if p >= percent / 100]
        count = sum(items)
        print(f"{percent / 100:.2f} {count}/{len(items)} " + (f"{count / len(items):.4f}" if items else "NA"))


if __name__ == "__main__":
    main()

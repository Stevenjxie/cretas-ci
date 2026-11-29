"""Protected-set and grouped-split checks for the R2 corpus."""
import re
from collections import Counter, defaultdict
from pathlib import Path

from student_cases import digest
from distill_common import read_jsonl, sha256_file
from distill_leak_check import ProtectedIndex, fingerprint
from flywheel_reviewed import normalized


def protected_sets(sealed, bench, s0b):
    files = [Path(p) for p in (sealed, bench, s0b)]
    hashes = {row["sha256"] for row in read_jsonl(files[0])}
    if not hashes or any(not re.fullmatch(r"[0-9a-f]{64}", h) for h in hashes):
        raise ValueError("Invalid sealed_decision_v3 fingerprint file")
    bench_rows, s0b_rows = (read_jsonl(path) for path in files[1:])
    if len(bench_rows) != 210 or len(s0b_rows) != 60:
        raise ValueError("Protected upload suites must contain 210 and 60 rows")
    texts = [row["question"] for row in bench_rows] + [row["q"] for row in s0b_rows]
    if any(not isinstance(text, str) or not text.strip() for text in texts):
        raise ValueError("Empty protected question")
    return ProtectedIndex(texts).attach_sealed(hashes), {
        name: {"count": count, "sha256": sha256_file(path)}
        for name, count, path in zip(
            ("sealed_decision_v3", "BENCH-UPLOAD-ASK", "S0B"),
            (len(hashes), len(bench_rows), len(s0b_rows)), files,
        )
    }


def split_for(card_id):
    return "test" if int(digest(card_id)[:8], 16) % 5 == 0 else "train"


def ngram_report(rows):
    counts = Counter()
    for row in rows:
        counts.update(fourgrams(row["utterance"]))
    return {
        "rows": len(rows),
        "max_count": max(counts.values(), default=0),
        "alerts": {gram: count for gram, count in counts.most_common() if count * 20 > len(rows)},
    }


def fourgrams(utterance):
    text = normalized(utterance)
    return {text[i:i + 4] for i in range(len(text) - 3)}


def audit_split(rows, protected):
    seen = set()
    ids = set()
    groups = defaultdict(set)
    sides = defaultdict(list)
    for row in rows:
        utterance = row["utterance"]
        key = fingerprint(utterance)
        if row["id"] in ids or key in seen or protected.check(utterance):
            raise ValueError("Duplicate or protected question")
        ids.add(row["id"])
        if row["split"] != split_for(row["scenario_id"]):
            raise ValueError("Scenario group crosses its fixed split")
        seen.add(key)
        for key in (row["scenario_id"], row["structure_id"]):
            groups[key].add(row["split"])
        sides[row["split"]].append(utterance)
    if any(len(splits) > 1 for splits in groups.values()):
        raise ValueError("Scenario or plan structure crosses splits")
    held_out = ProtectedIndex(sides["test"])
    if any(held_out.check(text) for text in sides["train"]):
        raise ValueError("Near duplicate crosses splits")
    return ngram_report(rows)

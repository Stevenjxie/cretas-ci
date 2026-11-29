"""Prepare, run and score independent LoRA points on one frozen F006 test set."""
import argparse
import hashlib
import json
import os
import random
import re
import subprocess
import sys
import time
import urllib.request
from collections import Counter
from pathlib import Path


POINTS = (0, 500, 2000, 5000, 10000)
FROZEN_COUNTS = (50, 50)
SYSTEM = (
    "只返回一个 JSON 对象，根键为 action 及对应字段。kind 是输入类型，不是动作。省略解释及未要求的键。\n"
    "决策动作只能是 select、continue、clarify、refuse。select 返回 action 和 option，option 填可见的随机选项 ID。"
    "continue 返回 action、option 和 page，沿用 state.previous 并翻到下一页。clarify 返回 action、option:null 和 missing，"
    "missing 是待补字段的字符串。refuse 返回 action、option:null 和 reason，reason 用 forbidden 或 unsupported。\n"
    "上传问数动作只能是 execute、clarify、refuse。execute 返回 action 和 plan。clarify 或 refuse 返回 action 和 reason。"
    "反问 reason 用 aggregation 或 column，拒答 reason 用 missing_column、forbidden 或 unsupported。\n"
    "Plan v1 使用 v:1 和 kind:scalar|grouped|ranking。measures 是 {id,col,agg,per,ent} 数组，id 为 m1 等短名，"
    "agg 用 sum|mean|min|max|count，per 用 row|day。按日先加总再求日均或日极值用 per:day。所有 col 填可见表头名称。\n"
    "仅在需要时添加 time:{col,ent}、filters:[{col,op,ent,quote}]、group_by:[{col 或 grain,ent}]、"
    "share:{of,denominator}、order:{by,dir,limit,ent}。同比和环比按月求两期合计。时间限制绑定日期实体。"
    "筛选用 eq 绑定值实体，空值用 is_null 并填写原文 quote。每个 ent 都是可见实体 ID 的 JSON 字符串数组，如 [\"E1\"]。"
    "禁止把 ent 写成字符串、null 或列值。重复提到同一列时绑定所有对应 ID。time 是单个对象，filters、group_by 是数组。"
    "未用节点省略，不要猜列或实体。\n"
)
MODEL_NAMES = {"models--Qwen--Qwen3-4B", "models--Qwen--Qwen3.5-9B",
               "models--Qwen3.5-9B", "models--mlx-community--Qwen3-4B-4bit",
               "models--mlx-community--Qwen3.5-9B-4bit"}
MODEL_27B = "qwen3.5:27b"


def read(path):
    return [json.loads(line) for line in Path(path).read_text(encoding="utf-8").splitlines() if line.strip()]


def write(path, rows):
    body = "".join(json.dumps(row, ensure_ascii=False) + "\n" for row in rows)
    path = Path(path)
    pending = path.with_suffix(path.suffix + ".pending")
    pending.write_text(body, encoding="utf-8", newline="\n")
    pending.replace(path)


def file_hash(path):
    with Path(path).open("rb") as handle:
        return hashlib.file_digest(handle, "sha256").hexdigest()


def messages(row, *, gold=False):
    user = json.dumps({"kind": row["kind"], "utterance": row["utterance"], "input": row["input"]},
                      ensure_ascii=False, separators=(",", ":"))
    prompt = [{"role": "system", "content": SYSTEM}, {"role": "user", "content": user}]
    if gold:
        answer = {k: v for k, v in row["target"].items() if k != "result"}
        prompt.append({"role": "assistant", "content": json.dumps(answer, ensure_ascii=False)})
    return prompt


def ordered_pool(rows):
    # Stratify the deterministic nested order by kind and action. Gold is only
    # used to prepare the training rows, outside the frozen evaluation prompts.
    pools = {}
    for row in rows:
        pools.setdefault((row["kind"], row["target"]["action"]), []).append(row)
    rng = random.Random("student-r2-fixed-order")
    ranked = []
    for key, group in sorted(pools.items()):
        group.sort(key=lambda row: row["id"])
        rng.shuffle(group)
        ranked.extend(((i + 0.5) / len(group), key, row) for i, row in enumerate(group))
    return [row for _, _, row in sorted(ranked, key=lambda item: (item[0], item[1]))]


def prepare_evaluation(gold, out, *, points=None, frozen_counts=FROZEN_COUNTS):
    """Prepare a 0-point probe before the training corpus clears its review."""
    gold, out = Path(gold), Path(out)
    held = read(gold)
    decision, upload = frozen_counts
    if min(decision, upload) < 1 or Counter(row["kind"] for row in held) != {
        "decision": decision, "upload": upload,
    }:
        raise ValueError(f"The frozen curve needs fifty held-out rows of each kind by default "
                         f"(expected {decision} decision / {upload} upload)")
    if any(row["split"] != "test" for row in held) or len({r["id"] for r in held}) != len(held):
        raise ValueError("Invalid frozen sample split or duplicate IDs")
    planned = [{"id": row["id"], "messages": messages(row)} for row in held]
    out.mkdir(exist_ok=True, parents=True)
    frozen = out / "eval-input.jsonl"
    previous = out / "curve-manifest.jsonl"
    if previous.exists() and read(previous)[0]["gold_sha256"] != file_hash(gold):
        raise ValueError("The frozen gold changed")
    if frozen.exists() and read(frozen) != planned:
        raise ValueError("Requested training points do not share the frozen test")
    write(frozen, planned)
    prepared = {"0": None, **(points or {})}
    write(previous, [{"gold_sha256": file_hash(gold), "eval_sha256": file_hash(frozen), "points": prepared}])


def prepare(folder, out, *, frozen_counts=FROZEN_COUNTS):
    folder, out = Path(folder), Path(out)
    if not out.is_dir():
        out.mkdir()
    gold = folder / "frozen-test.jsonl"
    held = read(gold)
    stage = 1000 if (folder / "stage-1000.json").is_file() else 500
    stage_path = folder / f"stage-{stage}.json"
    if not held or not stage_path.is_file():
        raise ValueError("Missing audited frozen test")
    if len({r["id"] for r in held}) != len(held):
        raise ValueError("Duplicate held-out IDs")
    train_path = folder / f"train-{stage}.jsonl"
    pilot = read(train_path)
    if stage == 500:
        quality = json.loads(stage_path.read_text(encoding="utf-8"))
        if (quality.get("manual_errors", 100) > 2 or quality.get("training_sha256") != file_hash(train_path)
                or quality.get("frozen_sha256") != file_hash(gold)):
            raise ValueError("The audited 500-row pilot changed")
    wide = folder / "train-10000.jsonl"
    all_rows = read(wide) if (folder / "stage-10000.json").is_file() else pilot
    if len(pilot) != stage or len(all_rows) not in {stage, 10000}:
        raise ValueError("Training stages do not match released row counts")
    if {row["scenario_id"] for row in held} & {row["scenario_id"] for row in all_rows}:
        raise ValueError("A test scenario also occurs in training")
    if all_rows[:len(pilot)] != pilot:
        raise ValueError("Expanded pool lost the audited pilot prefix")
    if len({row["id"] for row in all_rows + held}) != len(all_rows) + len(held):
        raise ValueError("Duplicate stage IDs")
    training_order = ordered_pool(pilot) + ordered_pool(all_rows[len(pilot):])
    manifests = {}
    for point in POINTS:
        if point > len(training_order):
            continue
        if point:
            target = out / str(point)
            target.mkdir(exist_ok=True)
            train = target / "train.jsonl"
            data = [{"messages": messages(row, gold=True)} for row in training_order[:point]]
            if train.is_file() and read(train) != data:
                raise ValueError("Prepared point already exists with different training rows")
            write(train, data)
            manifests[str(point)] = file_hash(train)
        else:
            manifests["0"] = None
    prepare_evaluation(gold, out, points=manifests, frozen_counts=frozen_counts)


def canada_clear():
    lock = Path.home() / "cretas-build/.build.lock"
    workers = subprocess.run(["pgrep", "-f", "[R]unner.Worker"], check=False, capture_output=True).returncode
    if lock.exists() or workers != 1:
        raise RuntimeError("Canada build lock or active CI worker; yield the host")
    probe = subprocess.check_output(["/usr/bin/memory_pressure", "-Q"], text=True)
    free = re.search(r"System-wide memory free percentage: (\d+)%", probe)
    if not free or int(free[1]) < 60:
        raise RuntimeError("Canada memory headroom is below 60%; yield the host")


def memory():
    import mlx.core as mx

    return mx.get_peak_memory()


def verify_base(model, folder):
    if (not model.is_dir() or model.parent.name != "snapshots" or model.parent.parent.name not in MODEL_NAMES
            or not (model.name == "local" or re.fullmatch(r"[0-9a-f]{40,64}", model.name))):
        raise ValueError("Use a local Qwen3-4B or Qwen3.5-9B snapshot")
    weights = sorted(model.glob("model*.safetensors"))
    if not weights:
        raise ValueError("Missing MLX weights")
    files = weights + sorted(model.glob("tokenizer*")) + [model / "config.json"]
    template = model / "chat_template.jinja"
    if template.is_file():
        files.append(template)
    identity = {"family": model.parent.parent.name, "snapshot": model.name,
                "sha256": {p.name: file_hash(p) for p in files if p.is_file()}}
    pinned = folder / "mlx-base.jsonl"
    if pinned.is_file() and read(pinned) != [identity]:
        raise ValueError("MLX curve points must use the same base weights and tokenizer")
    write(pinned, [identity])
    return identity


def resume_predictions(checkpoint, base, manifest, planned):
    saved_base, saved_manifest, *predictions = read(checkpoint)
    keys = ("eval_sha256", "gold_sha256")
    ids = [row["id"] for row in predictions]
    if (saved_base != base or any(saved_manifest[key] != manifest[key] for key in keys)
            or not 0 < len(ids) < len(planned) or ids != [row["id"] for row in planned[:len(ids)]]
            or any(set(row) != {"id", "outcome"} for row in predictions)):
        raise ValueError("Baseline checkpoint does not match the model and frozen test prefix")
    return predictions


def run_mlx(folder, point, model, output, *, probe_steps=None, resume_zero=None):
    import platform

    if platform.system() != "Darwin" or platform.machine() != "arm64":
        raise RuntimeError("Run the MLX training points on the Canada Apple Silicon mini")
    canada_clear()
    from mlx_lm import generate, load
    from mlx_lm.sample_utils import make_sampler

    model = model.resolve()
    base = verify_base(model, folder)
    os.environ["HF_HUB_OFFLINE"] = "1"
    os.environ["TOKENIZERS_PARALLELISM"] = "false"
    manifest, = read(folder / "curve-manifest.jsonl")
    eval_path = folder / "eval-input.jsonl"
    if manifest["eval_sha256"] != file_hash(eval_path) or str(point) not in manifest["points"]:
        raise ValueError("Unprepared point or changed frozen evaluation prompt")
    if probe_steps is not None and (point != 500 or probe_steps != 100):
        raise ValueError("Use a 100-step readiness probe for the released 500-row point")
    if resume_zero is not None and point:
        raise ValueError("Only the untrained baseline can resume from predictions")
    adapter = None
    peak = None
    training_seconds = None
    epochs = 2
    max_length = 4096
    if point:
        train = folder / str(point) / "train.jsonl"
        if file_hash(train) != manifest["points"][str(point)]:
            raise ValueError("Prepared training rows changed")
        adapter = folder / str(point) / ("probe-adapter" if probe_steps else "adapter")
        if adapter.exists():
            raise ValueError("Point already has an adapter; use an isolated clean run directory")
        command = [
            "nice", "-n", "19", sys.executable, "-u", "-c",
            "import mlx.core as mx; from mlx_lm.lora import main; main(); "
            "print(f'STUDENT_R2_PEAK_BYTES={mx.get_peak_memory()}')",
            "--model", str(model), "--train", "--data", str(train.parent),
            "--adapter-path", str(adapter), "--fine-tune-type", "lora",
            "--iters", str(probe_steps or epochs * point), "--batch-size", "1", "--max-seq-length", str(max_length),
            "--seed", "13", "--mask-prompt", "--grad-checkpoint",
        ]
        started = time.monotonic()
        log_path = folder / str(point) / ("mlx-probe.log" if probe_steps else "mlx-training.log")
        with log_path.open("w", encoding="utf-8") as log:
            process = subprocess.Popen(command, stdout=log, stderr=subprocess.STDOUT)
            try:
                while process.poll() is None:
                    canada_clear()
                    try:
                        process.wait(timeout=5)
                    except subprocess.TimeoutExpired:
                        continue
            finally:
                if process.poll() is None:
                    process.terminate()
                    process.wait(timeout=15)
            if process.returncode:
                raise RuntimeError(f"MLX LoRA exited {process.returncode}; inspect mlx-training.log")
        training_seconds = time.monotonic() - started
        raw = log_path.read_text(encoding="utf-8", errors="replace")
        peaks = re.findall(r"^STUDENT_R2_PEAK_BYTES=(\d+)$", raw, re.M)
        if not peaks:
            raise RuntimeError("MLX training did not report a peak memory measurement")
        peak = max(map(int, peaks))
        if probe_steps:
            write(output, [{
                "point": point, "probe_steps": probe_steps, "wall_seconds": training_seconds,
                "steps_per_second": probe_steps / training_seconds, "training_peak_bytes": peak,
                "training_sha256": file_hash(train), "base_sha256": base["sha256"],
            }])
            return
    network, tokenizer = load(str(model), adapter_path=str(adapter) if adapter else None)
    sampler = make_sampler(temp=0)
    planned = read(eval_path)
    predictions = resume_predictions(resume_zero, base, manifest, planned) if resume_zero else []
    resumed_count = len(predictions)
    for row in planned[resumed_count:]:
        canada_clear()
        prompt = tokenizer.apply_chat_template(
            row["messages"], tokenize=False, add_generation_prompt=True, enable_thinking=False,
        )
        raw = generate(network, tokenizer, prompt=prompt, sampler=sampler, max_tokens=640, verbose=False)
        try:
            outcome = json.loads(raw)
        except json.JSONDecodeError:
            outcome = None
        predictions.append({"id": row["id"], "outcome": outcome})
        write(output, predictions)
    write(output.with_suffix(".meta.jsonl"), [
        {"point": point, "backend": "mlx", "snapshot": model.name, "model": model.parent.parent.name,
         "eval_sha256": manifest["eval_sha256"], "gold_sha256": manifest["gold_sha256"],
         "base_sha256": base["sha256"], "inference_peak_bytes": memory(), "training_peak_bytes": peak,
         "resumed_predictions": resumed_count,
         "training_seconds": training_seconds,
         "epochs": epochs,
         "max_sequence_length": max_length, "predictions_sha256": file_hash(output)},
    ])


def run_aurora_0(folder, output):
    """Score a preloaded 27B model only, keeping the Aurora F006 service first."""
    manifest, = read(folder / "curve-manifest.jsonl")
    eval_path = folder / "eval-input.jsonl"
    if file_hash(eval_path) != manifest["eval_sha256"]:
        raise ValueError("Frozen evaluation prompts changed")

    def call(endpoint, packet=None):
        body = json.dumps(packet).encode() if packet is not None else None
        request = urllib.request.Request("http://127.0.0.1:11434/api/" + endpoint, data=body,
                                         headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(request, timeout=120) as response:
            return json.load(response)

    def resident_model():
        models = call("ps")["models"]
        entry = next((m for m in models if m["name"] == MODEL_27B), None)
        if entry is None or len(models) > 1:
            raise RuntimeError("Aurora requires a preloaded 27B model with a dedicated idle inference slot")
        return entry["digest"]

    identity = resident_model()
    predictions = []
    for row in read(eval_path):
        if resident_model() != identity:
            raise RuntimeError("Aurora resident model changed during point 0")
        reply = call("chat", {"model": MODEL_27B, "messages": row["messages"], "stream": False, "think": False,
                              "format": "json", "options": {"temperature": 0, "num_predict": 640}})
        try:
            outcome = json.loads(reply["message"]["content"])
        except json.JSONDecodeError:
            outcome = None
        predictions.append({"id": row["id"], "outcome": outcome})
        write(output, predictions)
    write(output.with_suffix(".meta.jsonl"), [
        {"point": 0, "backend": "aurora-ollama", "model": MODEL_27B, "snapshot": identity,
         "eval_sha256": manifest["eval_sha256"], "gold_sha256": manifest["gold_sha256"],
         "predictions_sha256": file_hash(output)},
    ])


def score(gold_path, predicted_path, output):
    import student_cases  # noqa: F401  # initialize the repository import roots
    from smartbi.services.upload_ask.entity_scan import scan
    from smartbi.services.upload_ask.plan import Plan
    from smartbi.services.upload_ask.plan_validate import validate
    from student_plan import execute_plan, number_uses, table

    metadata, = read(predicted_path.with_suffix(".meta.jsonl"))
    if (metadata["gold_sha256"] != file_hash(gold_path)
            or metadata["predictions_sha256"] != file_hash(predicted_path)):
        raise ValueError("Predictions do not match the fixed test or file hash")
    gold = read(gold_path)
    records = read(predicted_path)
    preds = {row["id"]: row["outcome"] for row in records}
    if len(preds) != len(records) or set(preds) != {row["id"] for row in gold}:
        raise ValueError("Every frozen test item must have one prediction")
    by_kind = {"decision": Counter(), "upload": Counter()}
    for row in gold:
        result = by_kind[row["kind"]]
        result["n"] += 1
        answer = preds[row["id"]]
        target = row["target"]
        action = answer.get("action") if isinstance(answer, dict) else None
        result["invalid_output"] += int(action is None)
        if row["kind"] == "decision":
            correct = answer == target
            result["correct"] += int(correct)
            result["wrong_excluding_clarification"] += int(not correct and action != "clarify")
            result["clarification"] += int(action == "clarify")
            continue
        if target["action"] != "execute":
            result["non_execute_n"] += 1
            result["non_execute_correct"] += int(answer == target)
            result["unexpected_execute"] += int(action == "execute")
            continue
        result["executable_n"] += 1
        if action != "execute":
            continue
        try:
            frame, card = table(row["source"])
            text = row["utterance"]
            entities = scan(text, card, locale="zh-CN")
            plan = Plan.model_validate(answer.get("plan"))
            validate(plan, card, entities, question=text, locale="zh-CN", number_uses=number_uses(entities, plan))
            result["valid_plan"] += 1
            expected = target["result"]
            qualifiers = {"periods": row["periods"]} if "periods" in row else {}
            actual = execute_plan(frame, card, plan, entities, text, qualifiers)
            result["correct_number"] += int(len(plan.measures) == 1 and expected == actual)
        except (ValueError, TypeError, ArithmeticError, KeyError):
            continue
    metrics = {}
    for kind, counters in by_kind.items():
        n = counters["n"] if kind == "decision" else counters["executable_n"]
        keys = ("correct", "wrong_excluding_clarification", "clarification") if kind == "decision" else (
            "valid_plan", "correct_number",
        )
        metrics[kind] = {key: {"count": counters[key], "n": n, "rate": counters[key] / n if n else None}
                         for key in keys} | {"counts": dict(counters)}
    write(output, [dict(metadata, metrics=metrics)])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_subparsers(dest="mode", required=True)
    mode = modes.add_parser("prepare")
    mode.add_argument("folder", type=Path)
    mode.add_argument("out", type=Path)
    mode.add_argument("--frozen-counts", type=int, nargs=2, metavar=("DECISION", "UPLOAD"), default=FROZEN_COUNTS)
    mode = modes.add_parser("prepare-zero")
    mode.add_argument("gold", type=Path)
    mode.add_argument("out", type=Path)
    mode.add_argument("--frozen-counts", type=int, nargs=2, metavar=("DECISION", "UPLOAD"), default=FROZEN_COUNTS)
    mode = modes.add_parser("run-mlx")
    mode.add_argument("folder", type=Path)
    mode.add_argument("point", type=int, choices=POINTS)
    mode.add_argument("model", type=Path)
    mode.add_argument("out", type=Path)
    mode.add_argument("--probe-steps", type=int, choices=(100,))
    mode.add_argument("--resume-zero", type=Path)
    mode = modes.add_parser("run-aurora-0")
    mode.add_argument("folder", type=Path)
    mode.add_argument("out", type=Path)
    mode = modes.add_parser("score")
    mode.add_argument("gold", type=Path)
    mode.add_argument("predictions", type=Path)
    mode.add_argument("out", type=Path)
    args = parser.parse_args()
    if args.mode == "prepare":
        prepare(args.folder, args.out, frozen_counts=args.frozen_counts)
    elif args.mode == "prepare-zero":
        prepare_evaluation(args.gold, args.out, frozen_counts=args.frozen_counts)
    elif args.mode == "run-mlx":
        run_mlx(args.folder, args.point, args.model, args.out,
                probe_steps=args.probe_steps, resume_zero=args.resume_zero)
    elif args.mode == "run-aurora-0":
        run_aurora_0(args.folder, args.out)
    else:
        score(args.gold, args.predictions, args.out)


if __name__ == "__main__":
    main()

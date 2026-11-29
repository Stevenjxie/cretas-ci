"""Run paired local CUDA QLoRA points with the frozen student_curve inputs."""

import argparse
import json
import math
import random
import re
import time
from pathlib import Path

from student_curve import file_hash, read, write


def prompt_tokens(tokenizer, messages):
    rendered = tokenizer.apply_chat_template(
        messages, tokenize=False, add_generation_prompt=True, enable_thinking=False,
    )
    return tokenizer.encode(rendered, add_special_tokens=False)


def load_base(path):
    import bitsandbytes as bnb
    import torch
    from transformers import AutoConfig, AutoModelForCausalLM, AutoTokenizer, BitsAndBytesConfig, Qwen3_5Config

    if not torch.cuda.is_available() or not torch.cuda.is_bf16_supported():
        raise RuntimeError("A BF16-capable CUDA GPU is required")
    quantization = BitsAndBytesConfig(
        load_in_4bit=True,
        bnb_4bit_quant_type="nf4",
        bnb_4bit_use_double_quant=True,
        bnb_4bit_compute_dtype=torch.bfloat16,
        llm_int8_skip_modules=["model.embed_tokens"],
    )
    config = AutoConfig.from_pretrained(path, local_files_only=True)
    if not isinstance(config, Qwen3_5Config):
        raise ValueError("Use the local Qwen3.5 architecture")
    # The upstream checkpoint includes a vision tower. Keep only the original text
    # weights, including the untied language-model head, for these text-only rows.
    model, loading = AutoModelForCausalLM.from_pretrained(
        path, config=config.get_text_config(), local_files_only=True, dtype=torch.bfloat16,
        quantization_config=quantization, device_map={"": 0}, attn_implementation="sdpa",
        key_mapping={r"^model\.language_model\.": "model."}, output_loading_info=True,
    )
    if loading["missing_keys"] or loading["mismatched_keys"]:
        raise RuntimeError("The upstream checkpoint did not populate every text weight")
    tokenizer = AutoTokenizer.from_pretrained(path, local_files_only=True)
    if not any(isinstance(layer, bnb.nn.Linear4bit) for layer in model.modules()):
        raise RuntimeError("The base did not load in NF4")
    return model, tokenizer


def training_tokens(tokenizer, rows, max_length):
    examples = []
    shortened = 0
    for row in rows:
        messages = row["messages"]
        prefix = prompt_tokens(tokenizer, messages[:-1])
        answer = tokenizer.encode(messages[-1]["content"], add_special_tokens=False)
        answer.append(tokenizer.eos_token_id)
        if len(prefix) + len(answer) > max_length:
            # On the short-sequence retry, retain the entire question, context and
            # answer. Only trim instructions shared by the whole training set.
            instructions = tokenizer.encode(messages[0]["content"], add_special_tokens=False)
            retained = len(instructions) - (len(prefix) + len(answer) - max_length) - 8
            if messages[0]["role"] != "system" or retained <= 0:
                raise ValueError("Sequence cap would truncate a training question or answer")
            system = dict(messages[0], content=tokenizer.decode(instructions[:retained]))
            prefix = prompt_tokens(tokenizer, [system, *messages[1:-1]])
            if len(prefix) + len(answer) > max_length:
                raise ValueError("Shortened training prompt still exceeds the sequence cap")
            shortened += 1
        examples.append((prefix + answer, len(answer)))
    return examples, shortened


def train(model, tokenizer, rows, max_length, steps, adapter):
    import torch
    from peft import LoraConfig, get_peft_model

    seed = 13
    randomizer = random.Random(seed)
    torch.manual_seed(seed)
    examples, shortened = training_tokens(tokenizer, rows, max_length)
    print(f"training_rows={len(examples)} max_tokens={max(len(ids) for ids, _ in examples)} "
          f"shortened_system_prompts={shortened}", flush=True)
    model = get_peft_model(model, LoraConfig(
        r=8, lora_alpha=16, lora_dropout=0.0, task_type="CAUSAL_LM",
        target_modules=(r"model\.layers\.\d+\..*\."
                        r"(q_proj|k_proj|v_proj|o_proj|gate_proj|up_proj|down_proj|in_proj_qkv|in_proj_z|out_proj)"),
    ))
    model.gradient_checkpointing_enable(gradient_checkpointing_kwargs={"use_reentrant": False})
    model.train()
    params = [parameter for parameter in model.parameters() if parameter.requires_grad]
    optimizer = torch.optim.AdamW(params, lr=1e-4)
    torch.cuda.reset_peak_memory_stats()
    torch.cuda.synchronize()
    started = time.monotonic()
    tokens = 0
    completed = 0
    while completed < steps:
        randomizer.shuffle(examples)
        for ids, answer_length in examples:
            inputs = torch.tensor([ids[:-1]], device="cuda")
            labels = torch.tensor(ids[-answer_length:], device="cuda")
            logits = model(input_ids=inputs, use_cache=False, logits_to_keep=answer_length).logits
            loss = torch.nn.functional.cross_entropy(logits[0].float(), labels)
            loss.backward()
            torch.nn.utils.clip_grad_norm_(params, 1.0, error_if_nonfinite=True)
            optimizer.step()
            optimizer.zero_grad(set_to_none=True)
            tokens += len(ids)
            completed += 1
            if completed == 1 or completed % 10 == 0 or completed == steps:
                value = loss.item()
                if not math.isfinite(value):
                    raise RuntimeError(f"Non-finite training loss at step {completed}")
                elapsed = time.monotonic() - started
                print(f"step={completed}/{steps} loss={value:.5f} seconds={elapsed:.2f} "
                      f"peak_reserved_bytes={torch.cuda.max_memory_reserved()}", flush=True)
            if completed == steps:
                break
    torch.cuda.synchronize()
    elapsed = time.monotonic() - started
    if adapter is not None:
        model.save_pretrained(adapter)
    return {
        "steps": completed, "training_seconds": elapsed, "steps_per_second": completed / elapsed,
        "tokens_per_second": tokens / elapsed, "training_tokens": tokens,
        "shortened_system_prompts": shortened,
        "training_peak_bytes": torch.cuda.max_memory_allocated(),
        "training_peak_reserved_bytes": torch.cuda.max_memory_reserved(),
    }


def predict(model, tokenizer, planned, output, identity):
    import torch

    model.eval()
    torch.cuda.reset_peak_memory_stats()
    started = time.monotonic()
    checkpoint = output.with_suffix(".run.jsonl")
    if checkpoint.exists():
        if read(checkpoint) != [identity]:
            raise ValueError("The predictions were produced by a different run")
    else:
        write(checkpoint, [identity])
    predictions = read(output) if output.exists() else []
    if [row["id"] for row in predictions] != [row["id"] for row in planned[:len(predictions)]]:
        raise ValueError("The predictions do not match the frozen input prefix")
    for index, row in enumerate(planned[len(predictions):], start=len(predictions) + 1):
        ids = prompt_tokens(tokenizer, row["messages"])
        inputs = torch.tensor([ids], device="cuda")
        with torch.inference_mode():
            reply = model.generate(
                input_ids=inputs, attention_mask=torch.ones_like(inputs),
                do_sample=False, max_new_tokens=640, pad_token_id=tokenizer.eos_token_id,
                eos_token_id=list(dict.fromkeys([tokenizer.eos_token_id, model.config.eos_token_id])),
            )[0, len(ids):]
        raw = tokenizer.decode(reply, skip_special_tokens=True)
        try:
            outcome = json.loads(raw)
        except json.JSONDecodeError:
            outcome = None
        predictions.append({"id": row["id"], "outcome": outcome})
        write(output, predictions)
        if index == 1 or index % 5 == 0 or index == len(planned):
            print(f"predictions={index}/{len(planned)} tokens_last={len(reply)}", flush=True)
    write(output.with_suffix(".meta.jsonl"), [dict(
        identity, predictions_sha256=file_hash(output), inference_seconds=time.monotonic() - started,
        inference_peak_bytes=torch.cuda.max_memory_allocated(),
        inference_peak_reserved_bytes=torch.cuda.max_memory_reserved(),
    )])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("baseline", "probe", "fit", "evaluate"))
    parser.add_argument("curve", type=Path)
    parser.add_argument("gold", type=Path)
    parser.add_argument("model", type=Path)
    parser.add_argument("base_manifest", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--max-sequence-length", type=int, default=4096)
    args = parser.parse_args()
    import torch

    supplied = json.loads(args.base_manifest.read_text(encoding="utf-8"))
    config_path = args.model / "config.json"
    config = json.loads(config_path.read_text(encoding="utf-8"))
    text_config = config["text_config"]
    shape = (text_config["hidden_size"], text_config["num_hidden_layers"], text_config["vocab_size"])
    if (not re.fullmatch(r"[0-9a-f]{40}", supplied["revision"])
            or args.model.name != supplied["revision"]
            or file_hash(config_path) != supplied["sha256"]["config.json"]
            or shape != (4096, 32, 248320)):
        raise ValueError("Use the pinned upstream Qwen3.5-9B snapshot")
    manifest, = read(args.curve / "curve-manifest.jsonl")
    eval_path = args.curve / "eval-input.jsonl"
    train_path = args.curve / "500/train.jsonl"
    for path, expected in (
        (args.gold, manifest["gold_sha256"]), (eval_path, manifest["eval_sha256"]),
        (train_path, manifest["points"]["500"]),
    ):
        if file_hash(path) != expected:
            raise ValueError(f"Curve input changed: {path.name}")
    point = 0 if args.mode == "baseline" else 500
    identity = {
        "point": point, "backend": "cuda-bnb-nf4", "model": supplied["model"],
        "revision": supplied["revision"], "base_sha256": supplied["sha256"],
        "gold_sha256": manifest["gold_sha256"], "eval_sha256": manifest["eval_sha256"],
        "training_sha256": manifest["points"]["500"] if point else None,
        "runner_sha256": file_hash(__file__),
    }
    args.output.mkdir(exist_ok=True, parents=True)
    adapter = args.output / "adapter"
    model, tokenizer = load_base(args.model)
    print(f"device={torch.cuda.get_device_name()} mode={args.mode} "
          f"base_reserved_bytes={torch.cuda.memory_reserved()}", flush=True)
    if args.mode in {"probe", "fit"}:
        rows = read(train_path)
        if len(rows) != 500:
            raise ValueError("The 500 point requires exactly 500 released training samples")
        probe = args.mode == "probe"
        stats = train(model, tokenizer, rows, args.max_sequence_length, 100 if probe else 1000,
                      None if probe else adapter)
        write(args.output / f"{args.mode}.jsonl", [dict(
            identity, **stats, max_sequence_length=args.max_sequence_length,
            epochs=None if probe else 2,
        )])
        return
    if args.mode == "evaluate":
        from peft import PeftModel

        fit, = read(args.output / "fit.jsonl")
        if any(fit[key] != value for key, value in identity.items()) or fit["steps"] != 1000:
            raise ValueError("The adapter must come from the same released 500-row experiment")
        identity.update({key: fit[key] for key in (
            "training_seconds", "training_peak_bytes", "training_peak_reserved_bytes",
            "max_sequence_length", "epochs",
        )})
        identity["adapter_sha256"] = file_hash(adapter / "adapter_model.safetensors")
        model = PeftModel.from_pretrained(model, adapter)
    predict(model, tokenizer, read(eval_path), args.output / f"predictions-{point}.jsonl", identity)


if __name__ == "__main__":
    main()
